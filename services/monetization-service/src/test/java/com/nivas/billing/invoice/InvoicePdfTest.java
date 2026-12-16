package com.nivas.billing.invoice;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;

class InvoicePdfTest {

    private final InvoicePdf pdf = new InvoicePdf();

    @Test
    void anIntraStateInvoicePrintsBothPartiesAndCgstAndSgst() throws IOException {
        Invoice invoice = invoice(GstBreakdown.inclusive(99_900, 18, true),
                new Invoice.Parties("29", "29", "29AAACN1234F1ZQ", "Nivas Realty Pvt Ltd", "1 MG Road, Bengaluru",
                        "Kavya Rao Properties", "29ABCDE1234F1ZW", "12 Residency Road, Bengaluru, Karnataka 560025"));

        byte[] bytes = pdf.render(invoice);
        assertThat(new String(bytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        String text = text(bytes);
        assertThat(text).contains("Tax invoice", "NIV/2026-27/000042", "Nivas Realty Pvt Ltd", "29AAACN1234F1ZQ",
                "Kavya Rao Properties", "29ABCDE1234F1ZW", "Karnataka (29)", "CGST @ 9%", "SGST @ 9%", "999.00");
        assertThat(text).doesNotContain("IGST", InvoicePdf.GSTIN_PENDING);
        assertThat(InvoicePdf.fileName(invoice)).isEqualTo("NIV-2026-27-000042.pdf");
    }

    @Test
    void anUnconfiguredSellerPrintsGstinPendingAndAnUnregisteredBuyerIsSaidToBe() throws IOException {
        Invoice invoice = invoice(GstBreakdown.inclusive(49_900, 18, false),
                new Invoice.Parties("29", "27", "", "", "", null, null, null));

        String text = text(pdf.render(invoice));
        assertThat(text).contains(InvoicePdf.GSTIN_PENDING, "Unregistered buyer", "Maharashtra (27)", "IGST @ 18%",
                "499.00");
        assertThat(text).doesNotContain("CGST");
    }

    private static Invoice invoice(GstBreakdown gst, Invoice.Parties parties) {
        return new Invoice(UUID.randomUUID(), UUID.randomUUID(), "NIV/2026-27/000042", "2026-27", 42,
                Instant.parse("2026-12-16T10:00:00Z"), "LISTING_5", "5 listings", "INR", gst.totalPaise(), 0, null,
                gst, parties);
    }

    private static String text(byte[] bytes) throws IOException {
        PdfReader reader = new PdfReader(bytes);
        try {
            PdfTextExtractor extractor = new PdfTextExtractor(reader);
            StringBuilder all = new StringBuilder();
            for (int page = 1; page <= reader.getNumberOfPages(); page++) {
                all.append(extractor.getTextFromPage(page)).append('\n');
            }
            return all.toString();
        } finally {
            reader.close();
        }
    }
}
