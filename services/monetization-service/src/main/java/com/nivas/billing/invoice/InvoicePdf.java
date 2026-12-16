package com.nivas.billing.invoice;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import org.springframework.stereotype.Component;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;

/**
 * Renders an issued invoice as a PDF (BE2-21).
 *
 * <p>Everything printed comes from the invoice row, the copies taken at issue,
 * never from current settings or billing details, so the PDF of an invoice is
 * the same document however often and whenever it is downloaded. A seller
 * registration that was not configured at issue prints as "GSTIN pending"
 * rather than a blank, so a local or demo invoice cannot pass for a real one.
 *
 * <p>The built-in Helvetica has no rupee sign, so amounts say INR.
 */
@Component
public class InvoicePdf {

    static final String GSTIN_PENDING = "GSTIN pending";

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);
    private static final Font TITLE = new Font(Font.HELVETICA, 16, Font.BOLD);
    private static final Font HEADING = new Font(Font.HELVETICA, 10, Font.BOLD);
    private static final Font BODY = new Font(Font.HELVETICA, 10, Font.NORMAL);
    private static final Font SMALL = new Font(Font.HELVETICA, 8, Font.NORMAL);

    /** The download's file name: the invoice number with its slashes made safe, "NIV-2026-27-000123.pdf". */
    public static String fileName(Invoice invoice) {
        return invoice.getInvoiceNumber().replaceAll("[^A-Za-z0-9-]", "-") + ".pdf";
    }

    public byte[] render(Invoice invoice) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document document = new Document(PageSize.A4, 48, 48, 48, 48);
        PdfWriter.getInstance(document, out);
        document.addTitle("Tax invoice " + invoice.getInvoiceNumber());
        document.open();

        document.add(new Paragraph("Tax invoice", TITLE));
        document.add(spacer());

        PdfPTable header = table(2);
        header.addCell(block("From",
                orPending(invoice.getSellerLegalName(), "Seller name pending"),
                orPending(invoice.getSellerAddress(), "Registered address pending"),
                "GSTIN: " + orPending(invoice.getSellerGstin(), GSTIN_PENDING),
                "State: " + stateLabel(invoice.getSellerStateCode(), invoice.getSellerState())));
        header.addCell(block("Invoice",
                "Number: " + invoice.getInvoiceNumber(),
                "Date: " + DATE.format(LocalDate.ofInstant(invoice.getIssuedAt(), InvoiceService.INDIA)),
                "Financial year: " + invoice.getFinancialYear(),
                "Order: " + invoice.getOrderId()));
        document.add(header);
        document.add(spacer());

        PdfPTable buyer = table(1);
        if (invoice.getBuyerLegalName() != null) {
            buyer.addCell(block("Bill to",
                    invoice.getBuyerLegalName(),
                    invoice.getBuyerAddress(),
                    invoice.getBuyerGstin() != null ? "GSTIN: " + invoice.getBuyerGstin() : "Unregistered",
                    "Place of supply: " + stateLabel(invoice.getPlaceOfSupplyCode(), invoice.getPlaceOfSupply())));
        } else {
            buyer.addCell(block("Bill to",
                    "Unregistered buyer",
                    "Place of supply: " + stateLabel(invoice.getPlaceOfSupplyCode(), invoice.getPlaceOfSupply())));
        }
        document.add(buyer);
        document.add(spacer());

        PdfPTable lines = new PdfPTable(new float[] { 3f, 1.2f });
        lines.setWidthPercentage(100);
        lines.addCell(cell("Description", HEADING, Element.ALIGN_LEFT));
        lines.addCell(cell("Amount (INR)", HEADING, Element.ALIGN_RIGHT));
        lines.addCell(cell(invoice.getPackageName() + " (" + invoice.getPackageCode() + ")", BODY, Element.ALIGN_LEFT));
        lines.addCell(money(invoice.getListPricePaise()));
        if (invoice.getDiscountPaise() > 0) {
            String coupon = invoice.getCouponCode() != null ? " (" + invoice.getCouponCode() + ")" : "";
            lines.addCell(cell("Discount" + coupon, BODY, Element.ALIGN_LEFT));
            lines.addCell(money(-invoice.getDiscountPaise()));
        }
        lines.addCell(cell("Taxable value", BODY, Element.ALIGN_LEFT));
        lines.addCell(money(invoice.getTaxablePaise()));
        BigDecimal rate = BigDecimal.valueOf(invoice.getGstRatePercent());
        if (invoice.getSupplyType() == GstBreakdown.SupplyType.INTRA) {
            BigDecimal half = rate.divide(BigDecimal.TWO);
            lines.addCell(cell("CGST @ " + half.toPlainString() + "%", BODY, Element.ALIGN_LEFT));
            lines.addCell(money(invoice.getCgstPaise()));
            lines.addCell(cell("SGST @ " + half.toPlainString() + "%", BODY, Element.ALIGN_LEFT));
            lines.addCell(money(invoice.getSgstPaise()));
        } else {
            lines.addCell(cell("IGST @ " + rate.toPlainString() + "%", BODY, Element.ALIGN_LEFT));
            lines.addCell(money(invoice.getIgstPaise()));
        }
        lines.addCell(cell("Total", HEADING, Element.ALIGN_LEFT));
        PdfPCell total = cell(rupees(invoice.getTotalPaise()), HEADING, Element.ALIGN_RIGHT);
        lines.addCell(total);
        document.add(lines);
        document.add(spacer());

        document.add(new Paragraph("Prices include GST. This is a computer-generated invoice and needs no "
                + "signature. A correction to it is made by credit note, never by changing it.", SMALL));
        document.close();
        return out.toByteArray();
    }

    private static String stateLabel(String code, String name) {
        return code != null ? GstStates.label(code) : name;
    }

    private static String orPending(String value, String pending) {
        return value == null || value.isBlank() ? pending : value;
    }

    private static PdfPTable table(int columns) {
        PdfPTable table = new PdfPTable(columns);
        table.setWidthPercentage(100);
        return table;
    }

    private static PdfPCell block(String heading, String... lines) {
        Paragraph text = new Paragraph();
        text.add(new Phrase(heading + "\n", HEADING));
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                text.add(new Phrase(line + "\n", BODY));
            }
        }
        PdfPCell cell = new PdfPCell();
        cell.addElement(text);
        cell.setBorder(Rectangle.NO_BORDER);
        return cell;
    }

    private static PdfPCell cell(String text, Font font, int align) {
        PdfPCell cell = new PdfPCell(new Phrase(text, font));
        cell.setHorizontalAlignment(align);
        cell.setPadding(5);
        return cell;
    }

    private static PdfPCell money(long paise) {
        return cell(rupees(paise), BODY, Element.ALIGN_RIGHT);
    }

    private static String rupees(long paise) {
        return BigDecimal.valueOf(paise).movePointLeft(2).toPlainString();
    }

    private static Paragraph spacer() {
        return new Paragraph(" ", BODY);
    }
}
