package uga.menik.csx370.models;

import java.time.LocalDateTime;

public class ImportAttempt {
    
    /**
     * "Unique" identifier of the import attempt. Should only ever be 1
     */
    private final int importId;

    /**
     * Whether importing the data from dataset.csv is completely successful. "Completely successful"
     * meaning that all 1,500 rows were successfully imported at once and no interuptions/errors
     * occurred.
     */
    private final boolean successful;

    /**
     * The number of attempts have been made to import data from dataset.csv
     */
    private final int importAttempts;

    /**
     * The most recent (largest number) attempt where importing data from dataset.csv was 
     * completely successful. -1 if such an attempt hasn't occured yet
     */
    private final int successAttempt;

    /**
     * The last time an attempt to import data from dataset.csv was made
     */
    private final LocalDateTime lastAttemptTime;

    /**
     * The time of the most recent attempt wheer immporting data from dataset.csv was completely 
     * successful.
     */
    private final LocalDateTime successAttemptTime;

    public ImportAttempt(
            int importId,
            boolean successful,
            int importAttempts,
            int successAttempt,
            LocalDateTime lastAttemptTime,
            LocalDateTime successAttemptTime) {
        this.importId = importId;
        this.successful = successful;
        this.importAttempts = importAttempts;
        this.successAttempt = successAttempt;
        this.lastAttemptTime = lastAttemptTime;
        this.successAttemptTime = successAttemptTime;
    }

    public int getImportId() {
        return importId;
    }

    public boolean isSuccessful() {
        return successful;
    }

    public int getImportAttempts() {
        return importAttempts;
    }

    public int getSuccessAttempt() {
        return successAttempt;
    }

    public LocalDateTime getLastAttemptTime() {
        return lastAttemptTime;
    }

    public LocalDateTime getSuccessAttemptTime() {
        return successAttemptTime;
    }

}
