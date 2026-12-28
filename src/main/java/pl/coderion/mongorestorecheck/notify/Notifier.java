package pl.coderion.mongorestorecheck.notify;

import pl.coderion.mongorestorecheck.report.RunReport;

/** Delivers the result of a run to people. Implement it and register it as a bean. */
public interface Notifier {

    String name();

    /**
     * Sends the notification. Implementations must not log secrets such as webhook URLs. Throw a
     * {@link NotificationException} to have the reason logged; of other exceptions only the type
     * is.
     */
    void notify(RunReport report) throws Exception;
}
