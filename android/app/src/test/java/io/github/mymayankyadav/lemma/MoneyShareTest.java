package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import org.junit.Test;

public class MoneyShareTest {
    @Test public void spreadsheetsReachTheMoneyChooserWithoutBecomingStudySources() {
        assertTrue(ShareIntake.acceptedMoneyFile("statement.csv", "text/comma-separated-values"));
        assertTrue(ShareIntake.acceptedMoneyFile("statement.XLSX", "application/octet-stream"));
        assertTrue(ShareIntake.acceptedMoneyFile("statement", "application/vnd.ms-excel"));
        assertFalse(ShareIntake.acceptedFile("statement.csv", "text/csv"));
        assertFalse(ShareIntake.acceptedFile("statement.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    }

    @Test public void receiptSharingKeepsExecutableImageFormatsOutsideTheChooser() {
        assertTrue(ShareIntake.acceptedMoneyFile("receipt.png", "image/png"));
        assertFalse(ShareIntake.acceptedMoneyFile("receipt.svg", "image/svg+xml"));
        assertFalse(ShareIntake.acceptedMoneyFile("receipt.html", "text/html"));
        assertFalse(ShareIntake.acceptedMoneyFile(null, null));
    }
}
