package com.nivas.lead.crm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

class CsvTest {

    @Test
    void plainValuesPassThrough() {
        assertThat(Csv.cell("Asha")).isEqualTo("Asha");
        assertThat(Csv.cell(42)).isEqualTo("42");
        assertThat(Csv.cell(null)).isEmpty();
    }

    @Test
    void separatorsQuotesAndNewlinesAreQuoted() {
        assertThat(Csv.cell("Koramangala, Bengaluru")).isEqualTo("\"Koramangala, Bengaluru\"");
        assertThat(Csv.cell("the \"big\" one")).isEqualTo("\"the \"\"big\"\" one\"");
        assertThat(Csv.cell("line1\nline2")).isEqualTo("\"line1\nline2\"");
        assertThat(Csv.cell("a\r\nb")).isEqualTo("\"a\r\nb\"");
    }

    @Test
    void formulaTriggersAreNeutralised() {
        assertThat(Csv.cell("=1+1")).isEqualTo("'=1+1");
        assertThat(Csv.cell("+919876543210")).isEqualTo("'+919876543210");
        assertThat(Csv.cell("-2")).isEqualTo("'-2");
        assertThat(Csv.cell("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(Csv.cell("\tcmd")).isEqualTo("'\tcmd");
    }

    @Test
    void neutralisedFormulaIsStillQuotedWhenNeeded() {
        assertThat(Csv.cell("=HYPERLINK(\"http://x\",\"y\")"))
                .isEqualTo("\"'=HYPERLINK(\"\"http://x\"\",\"\"y\"\")\"");
    }

    @Test
    void triggerInTheMiddleIsHarmless() {
        assertThat(Csv.cell("a=b")).isEqualTo("a=b");
    }

    @Test
    void rowJoinsWithCommasAndEndsWithCrlf() {
        assertThat(Csv.row(Arrays.asList("a", null, "b,c"))).isEqualTo("a,,\"b,c\"\r\n");
    }
}
