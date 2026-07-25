package co.kuznetsov.mailkick.model;

import java.util.List;

/**
 * Configuration for the AutoClean feature.
 *
 * <p>When configured, MailKick runs hourly, scans each configured folder for emails older
 * than that folder's retention period, and permanently erases them via JMAP destroy.
 */
public final class AutoCleanConfig {

    private List<Folder> folders;

    /** Returns the list of folders to clean, each with its own retention period. */
    public List<Folder> getFolders() {
        return folders;
    }

    public void setFolders(List<Folder> folders) {
        this.folders = folders;
    }

    /** A single folder subject to retention-based erasure. */
    public static final class Folder {

        private final String path;
        private final int retentionDays;

        public Folder(String path, int retentionDays) {
            this.path = path;
            this.retentionDays = retentionDays;
        }

        /** Returns the full path of the folder to scan (e.g. {@code Inbox/Unworthy}). */
        public String getPath() {
            return path;
        }

        /** Returns how many days old an email must be in this folder to be erased. */
        public int getRetentionDays() {
            return retentionDays;
        }
    }
}
