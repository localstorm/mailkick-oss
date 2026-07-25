package co.kuznetsov.mailkick.server;

import co.kuznetsov.mailkick.agent.AgentPromptLoader;
import co.kuznetsov.mailkick.jmap.EmailFetcher;
import co.kuznetsov.mailkick.jmap.EmailMover;
import co.kuznetsov.mailkick.jmap.JmapRetry;
import co.kuznetsov.mailkick.jmap.MailboxResolver;
import co.kuznetsov.mailkick.model.AutoCleanConfig;
import co.kuznetsov.mailkick.model.HealthComponent;
import co.kuznetsov.mailkick.model.MailKickConfig;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scheduled task that runs hourly (first run one minute after startup) and permanently
 * erases emails that have been sitting longer than the configured retention period in
 * any of the AutoClean folders.
 */
public final class AutoCleanRunner {

    private static final Logger LOG = LoggerFactory.getLogger(
        AutoCleanRunner.class
    );

    private static final int RUN_INTERVAL_MS = 3_600_000; // 1 hour
    private static final int INITIAL_DELAY_MS = 60_000; // 1 minute

    private final AgentPromptLoader promptLoader;
    private final MailboxResolver resolver;
    private final EmailFetcher fetcher;
    private final EmailMover mover;
    private final HealthTracker healthTracker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * Constructs an {@code AutoCleanRunner} with all required dependencies.
     */
    public AutoCleanRunner(
        AgentPromptLoader promptLoader,
        MailboxResolver resolver,
        EmailFetcher fetcher,
        EmailMover mover,
        HealthTracker healthTracker
    ) {
        this.promptLoader = promptLoader;
        this.resolver = resolver;
        this.fetcher = fetcher;
        this.mover = mover;
        this.healthTracker = healthTracker;
    }

    /** Starts the background hourly-scheduling thread. */
    public void start() {
        running.set(true);
        Thread thread = new Thread(this::run, "mailkick-autoclean");
        thread.setDaemon(false);
        thread.start();
        LOG.info("AutoCleanRunner started");
    }

    /** Signals the scheduling thread to stop. */
    public void stop() {
        running.set(false);
        LOG.info("AutoCleanRunner stopped");
    }

    private void run() {
        // Wait INITIAL_DELAY_MS before the first run, then every RUN_INTERVAL_MS
        try {
            Thread.sleep(INITIAL_DELAY_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!running.get()) {
            return;
        }
        try {
            executeAutoClean();
        } catch (Exception e) {
            LOG.error("AutoClean bootstrap run failed: {}", e.getMessage(), e);
        }

        while (running.get()) {
            try {
                Thread.sleep(RUN_INTERVAL_MS);
                if (!running.get()) {
                    break;
                }
                executeAutoClean();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                LOG.error("AutoClean run failed: {}", e.getMessage(), e);
            }
        }
    }

    private void executeAutoClean() throws IOException {
        MailKickConfig config = promptLoader.getConfig();
        AutoCleanConfig autoClean = config.getAutoClean();
        if (autoClean == null || autoClean.getFolders() == null || autoClean.getFolders().isEmpty()) {
            LOG.info("AutoClean not configured, skipping");
            return;
        }

        for (AutoCleanConfig.Folder folder : autoClean.getFolders()) {
            try {
                cleanFolder(folder);
            } catch (RuntimeException e) {
                LOG.error(
                    "AutoClean failed to process folder {} (interrupted): {}",
                    folder.getPath(),
                    e.getMessage()
                );
                throw e;
            }
        }
    }

    private void cleanFolder(AutoCleanConfig.Folder folder) {
        String folderId = jmapRetry("autoclean.resolveFolder:" + folder.getPath(),
            () -> resolver.getMailboxId(folder.getPath()));
        List<String> emailIds = jmapRetry("autoclean.queryEmails:" + folder.getPath(),
            () -> fetcher.queryEmailsOlderThan(folderId, folder.getRetentionDays()));

        LOG.info(
            "AutoClean found {} qualifying email(s) in {} (retentionDays={})",
            emailIds.size(),
            folder.getPath(),
            folder.getRetentionDays()
        );

        for (String emailId : emailIds) {
            jmapRetryVoid("autoclean.destroy:" + emailId, () -> {
                String subject = fetcher.fetchEmailNode(emailId)
                    .map(node -> node.path("subject").asText(""))
                    .orElse("");
                mover.destroy(emailId, subject, folder.getPath());
                return null;
            });
        }
    }

    private <T> T jmapRetry(String name, JmapRetry.JmapOperation<T> op) {
        return JmapRetry.withRetry(
            name,
            op,
            msg -> healthTracker.recordFailure(HealthComponent.FASTMAIL, msg),
            () -> healthTracker.recordSuccess(HealthComponent.FASTMAIL)
        );
    }

    private void jmapRetryVoid(String name, JmapRetry.JmapOperation<Void> op) {
        JmapRetry.withRetry(
            name,
            op,
            msg -> healthTracker.recordFailure(HealthComponent.FASTMAIL, msg),
            () -> healthTracker.recordSuccess(HealthComponent.FASTMAIL)
        );
    }
}
