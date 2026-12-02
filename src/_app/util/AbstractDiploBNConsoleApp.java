package _app.util;

/**
 * Shared console helpers for DiploBN command-line applications.
 */
public abstract class AbstractDiploBNConsoleApp {


    protected final String requestedGamePageUrl(String[] args) {

        return DBNCliFormatting.requestedGamePageUrl(args);

    }

    protected final void printMetadata(
            String label,
            String value
    ) {

        DBNCliFormatting.printMetadata(label, value);

    }

    protected static String formatSeasonalSourcePhase(int sourcePhase) {

        return DBNCliFormatting.formatSourcePhase(sourcePhase);

    }

    protected static String formatNumericSourcePhase(int sourcePhase) {
        return DBNCliFormatting.formatNumericSourcePhase(sourcePhase);
    }

}
