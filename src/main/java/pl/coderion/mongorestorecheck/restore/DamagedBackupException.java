package pl.coderion.mongorestorecheck.restore;

/** The backup is not a complete, readable {@code mongodump} output. */
public class DamagedBackupException extends Exception {

    public DamagedBackupException(String message) {
        super(message);
    }
}
