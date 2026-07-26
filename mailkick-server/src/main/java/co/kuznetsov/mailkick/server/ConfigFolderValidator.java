package co.kuznetsov.mailkick.server;

import co.kuznetsov.mailkick.agent.AnthropicAgent;
import co.kuznetsov.mailkick.jmap.MailboxResolver;
import co.kuznetsov.mailkick.model.AutoCleanConfig;
import co.kuznetsov.mailkick.model.HealthComponent;
import co.kuznetsov.mailkick.model.MailKickConfig;
import co.kuznetsov.mailkick.model.config.MailKickConfigLoader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

/**
 * Background task that detects config changes and validates that every folder path
 * referenced in the config actually exists in the connected FastMail account.
 *
 * <p>Runs independently of {@link co.kuznetsov.mailkick.agent.AgentPromptLoader}'s reload
 * loop: it fetches the raw config XML itself on its own schedule and hashes it. The
 * (expensive, LLM-backed) folder extraction runs at most once per distinct config hash — its
 * result is cached against that hash. Every poll thereafter, as long as the hash is unchanged,
 * only re-runs the cheap {@link MailboxResolver#exists} check against the cached folder list, so
 * a folder that's still missing keeps failing health without any further LLM calls. Never blocks
 * config reload or the triage pipeline — a bad folder reference only surfaces via logs and
 * {@link HealthComponent#CONFIG_FOLDERS}.
 */
public final class ConfigFolderValidator {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigFolderValidator.class);

    private static final int POLL_INTERVAL_MS = 60_000; // 1 minute

    /** Backoff between retries of a single prompt's LLM extraction call after it fails. */
    private static final int EXTRACTION_RETRY_DELAY_MS = 5 * 60_000; // 5 minutes

    /** Literal sentinel the extraction prompt instructs the model to output when it finds no folders. */
    private static final String NO_FOLDERS_FOUND = "NO_FOLDERS_FOUND";

    private final MailKickConfigLoader configLoader;
    private final S3Client s3Client;
    private final String bucket;
    private final String key;
    private final AnthropicAgent anthropicAgent;
    private final MailboxResolver resolver;
    private final HealthTracker healthTracker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** Hash of the config for which {@link #extractedFolders} was successfully extracted. */
    private final AtomicReference<String> extractedHash = new AtomicReference<>();

    /** Folder list extracted for {@link #extractedHash}; re-checked for existence on every poll. */
    private final AtomicReference<Set<String>> extractedFolders = new AtomicReference<>();

    /**
     * Constructs a {@code ConfigFolderValidator} with all required dependencies.
     *
     * @param s3Client       the S3 client used to fetch the raw config XML
     * @param bucket         the S3 bucket containing the config object
     * @param key            the S3 object key of the config file
     * @param anthropicAgent the Anthropic agent used to extract folder paths from the config
     * @param resolver       the mailbox resolver used to check folder existence
     * @param healthTracker  the health tracker
     */
    public ConfigFolderValidator(
        S3Client s3Client,
        String bucket,
        String key,
        AnthropicAgent anthropicAgent,
        MailboxResolver resolver,
        HealthTracker healthTracker
    ) {
        this.configLoader = new MailKickConfigLoader(s3Client, bucket, key);
        this.s3Client = s3Client;
        this.bucket = bucket;
        this.key = key;
        this.anthropicAgent = anthropicAgent;
        this.resolver = resolver;
        this.healthTracker = healthTracker;
    }

    /** Starts the background polling thread. */
    public void start() {
        running.set(true);
        Thread thread = new Thread(this::run, "mailkick-config-folder-validator");
        thread.setDaemon(true);
        thread.start();
        LOG.info("ConfigFolderValidator started");
    }

    /** Signals the polling thread to stop. */
    public void stop() {
        running.set(false);
        LOG.info("ConfigFolderValidator stopped");
    }

    private void run() {
        while (running.get()) {
            try {
                checkForConfigChange();
            } catch (Exception e) {
                LOG.error("ConfigFolderValidator check failed: {}", e.getMessage(), e);
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void checkForConfigChange() throws IOException {
        String rawXml = fetchRawXml();
        String hash = sha256(rawXml);
        if (hash.equals(extractedHash.get())) {
            LOG.info("ConfigFolderValidator: config unchanged, re-checking cached folder(s) only");
        } else {
            extractOnce(hash);
            if (!hash.equals(extractedHash.get())) {
                // extractOnce abandoned this attempt because the config changed again mid-retry;
                // the next poll will pick up the newer hash from scratch.
                return;
            }
        }
        try {
            checkAllFoldersExist(extractedFolders.get());
        } catch (IOException e) {
            healthTracker.recordFailure(HealthComponent.CONFIG_FOLDERS, e.getMessage());
            throw e;
        }
        // recordSuccess only clears a FAIL that was set earlier; a clean first pass needs this
        // explicit call too since CONFIG_FOLDERS has no other writer to ever mark it healthy.
        healthTracker.recordSuccess(HealthComponent.CONFIG_FOLDERS);
    }

    /**
     * Runs the LLM-backed folder extraction for the config identified by {@code hash}, exactly
     * once per hash. A prompt whose LLM call fails or returns an unparseable response is retried
     * on its own with a {@value #EXTRACTION_RETRY_DELAY_MS}ms backoff — health stays FAIL for the
     * whole wait — but the retry loop re-checks the config hash before every sleep and aborts
     * immediately if a newer config has appeared, so a config edit made while stuck retrying is
     * picked up right away instead of finishing a stale extraction first.
     */
    private void extractOnce(String hash) throws IOException {
        MailKickConfig config = configLoader.load();
        Set<String> folders = new LinkedHashSet<>(deterministicFolders(config));
        for (Map.Entry<String, String> entry : config.getPrompts().entrySet()) {
            String promptName = entry.getKey();
            String promptBody = entry.getValue();
            Set<String> extracted = extractFoldersWithRetry(hash, promptName, config, promptBody);
            if (extracted == null) {
                // A newer config appeared while retrying this prompt; abandon this attempt and
                // let the next poll pick up the new hash from scratch.
                return;
            }
            folders.addAll(extracted);
        }
        LOG.info("ConfigFolderValidator extracted {} folder(s): {}", folders.size(), folders);
        extractedFolders.set(folders);
        extractedHash.set(hash);
    }

    /**
     * Extracts folders for a single prompt, retrying indefinitely on failure with a
     * {@value #EXTRACTION_RETRY_DELAY_MS}ms backoff. Returns {@code null} instead of retrying
     * further if {@code hash} is no longer the current config's hash.
     */
    private Set<String> extractFoldersWithRetry(String hash, String promptName, MailKickConfig config,
            String promptBody) throws IOException {
        while (true) {
            try {
                Set<String> result = extractFoldersFromPrompt(promptName, config, promptBody);
                healthTracker.recordSuccess(HealthComponent.CONFIG_FOLDERS);
                return result;
            } catch (IOException e) {
                String msg = "configFolderValidator.extractFolders[" + promptName + "] failed: " + e.getMessage();
                LOG.warn("ConfigFolderValidator: {}, retrying in {}ms", msg, EXTRACTION_RETRY_DELAY_MS);
                healthTracker.recordFailure(HealthComponent.CONFIG_FOLDERS, msg);
                if (!hash.equals(sha256(fetchRawXml()))) {
                    LOG.info("ConfigFolderValidator: config changed while retrying '{}', abandoning this attempt",
                        promptName);
                    return null;
                }
                try {
                    Thread.sleep(EXTRACTION_RETRY_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("ConfigFolderValidator extraction retry interrupted", ie);
                }
            }
        }
    }

    /**
     * Reads folder paths directly from typed {@link MailKickConfig} fields rather than relying
     * on the LLM to find them in text. These fields are unambiguous and always present in the
     * parsed config object, so there is no reason to risk an extraction miss on them.
     */
    private static List<String> deterministicFolders(MailKickConfig config) {
        List<String> folders = new ArrayList<>();
        addIfPresent(folders, config.getTriageFolder());
        addIfPresent(folders, config.getResolvedSpamFolder());
        addIfPresent(folders, config.getSentFolder());
        if (config.getAutoSpam() != null) {
            addIfPresent(folders, config.getAutoSpam().getPurgatoryFolder());
            addIfPresent(folders, config.getAutoSpam().getSummaryFolder());
        }
        if (config.getAutoClean() != null && config.getAutoClean().getFolders() != null) {
            for (AutoCleanConfig.Folder cleanFolder : config.getAutoClean().getFolders()) {
                addIfPresent(folders, cleanFolder.getPath());
            }
        }
        if (config.getMarkUnread() != null) {
            for (String pattern : config.getMarkUnread()) {
                addIfPresent(folders, stripWildcard(pattern));
            }
        }
        return folders;
    }

    private static void addIfPresent(List<String> folders, String folder) {
        if (folder != null && !folder.isBlank()) {
            folders.add(folder);
        }
    }

    private static String stripWildcard(String pattern) {
        int star = pattern.indexOf('*');
        if (star < 0) {
            return pattern;
        }
        String prefix = pattern.substring(0, star);
        if (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix;
    }

    private String fetchRawXml() {
        GetObjectRequest request = GetObjectRequest.builder().bucket(bucket).key(key).build();
        ResponseBytes<GetObjectResponse> responseBytes = s3Client.getObjectAsBytes(request);
        return responseBytes.asUtf8String();
    }

    private Set<String> extractFoldersFromPrompt(String promptName, MailKickConfig config, String promptBody)
            throws IOException {
        LOG.info("ConfigFolderValidator: analyzing prompt '{}'", promptName);
        String response = anthropicAgent.extractFolders(config, promptBody);
        return parseFolderLines(promptName, response);
    }

    private static Set<String> parseFolderLines(String promptName, String response) throws IOException {
        String trimmedResponse = response.strip();
        if (trimmedResponse.equals(NO_FOLDERS_FOUND)) {
            return Set.of();
        }
        Set<String> folders = new LinkedHashSet<>();
        for (String line : trimmedResponse.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) {
                folders.add(trimmed);
            }
        }
        return folders;
    }

    private Void checkAllFoldersExist(Set<String> folders) throws IOException {
        List<String> missing = new ArrayList<>();
        for (String folder : folders) {
            if (!resolver.exists(folder)) {
                missing.add(folder);
            }
        }
        if (!missing.isEmpty()) {
            for (String folder : missing) {
                LOG.error("ConfigFolderValidator: configured folder not found: {}", folder);
            }
            throw new IOException("Configured folder(s) not found: " + missing);
        }
        LOG.info("ConfigFolderValidator: all {} configured folder(s) validated successfully", folders.size());
        return null;
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
