package com.ems.document_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ems.document_service.letter.issue.LetterPdfRenderer;
import com.ems.document_service.letter.issue.LetterPdfRenderer.Content;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

/**
 * The PDF layout on its own: a multi-page fixture with long unbroken names, mixed scripts and
 * forced paragraph breaks. Writes target/letter-pdf-fixture/letter.pdf and one PNG per page for
 * visual inspection.
 */
class LetterPdfRendererTest {
    static final String REF = "0f8e5c1a-3b7d-4e2f-9a6c-5d4b3a2f1e0d";
    final LetterPdfRenderer renderer = new LetterPdfRenderer();

    static String fixtureBody() {
        String longName = "Wolfeschlegelsteinhausenbergerdorff-Μαρία-Ζωή Петрова-Łukasiewicz-Øvergård-Nguyễn";
        var sb = new StringBuilder();
        sb.append("Confirmation of employment\n\nDear Embassy of the Federal Republic of Germany, Consular Section,"
                + " Colombo 07 – Visa & Residence Permits <Attn: \"Ms. O'Brien\">\n\n{{letter.date}}\n\n");
        sb.append("We are pleased to confirm that ")
                .append(longName)
                .append(" has been employed with us since 2021-03-15 and is currently ACTIVE.\n\n");
        sb.append("Unbroken text: ").append("A".repeat(160)).append("\n\n");
        sb.append("Mixed scripts: Ελληνικά, Русский, Čeština, Français «guillemets», Español ñ, Türkçe ğ ş,"
                + " Tiếng Việt ạ ả ầ, € £ ¥ — “quotes” ‘single’ … ✓\n\n");
        sb.append("Not markup: <script>alert(1)</script> <img src=\"http://127.0.0.1:1/x.png\"/>"
                + " <link rel=\"stylesheet\" href=\"file:///etc/passwd\"/> & &amp; &#60;\n\n");
        for (int i = 1; i <= 40; i++)
            sb.append("Paragraph ")
                    .append(i)
                    .append(". This letter is provided at the employee's request for the purpose of a visa"
                            + " application. It confirms only the facts approved by Human Resources and makes"
                            + " no statement about salary, performance or future employment.\n")
                    .append("A second line in the same paragraph keeps its line break.\n\n");
        sb.append("Yours faithfully,\nHuman Resources Department");
        return sb.toString();
    }

    @Test
    void rendersAMultiPageFixtureWithBundledFontsAndTheReferenceOnEveryPage() throws Exception {
        var content = new Content(
                "Employment confirmation",
                "Ceylon Software Ἐργαστήριο (Pvt) Ltd",
                fixtureBody(),
                LocalDate.of(2026, 12, 25),
                REF,
                3);
        assertThat(renderer.unsupported(LetterPdfRenderer.printable(content), false))
                .isEmpty();
        byte[] pdf = renderer.render(content);
        var verified = renderer.verify(pdf, REF, 3);
        assertThat(verified.pages()).isGreaterThanOrEqualTo(3);
        String text = verified.text().replaceAll("\\s+", " ");
        assertThat(text)
                .contains("25 December 2026")
                .contains("Петрова")
                .contains("Nguyễn")
                .contains("<script>alert(1)</script>")
                .contains("Not digitally signed")
                .contains("Page 1 of " + verified.pages())
                .doesNotContain("{{letter.date}}");

        Path dir = Path.of("target/letter-pdf-fixture");
        Files.createDirectories(dir);
        Files.write(dir.resolve("letter.pdf"), pdf);
        try (var doc = Loader.loadPDF(pdf)) {
            // Only the bundled font, embedded (subset): nothing depends on fonts on the reader's machine.
            for (var page : doc.getPages())
                for (var name : page.getResources().getFontNames()) {
                    PDFont f = page.getResources().getFont(name);
                    assertThat(f.getName()).contains("DejaVuSans");
                    assertThat(f.isEmbedded()).isTrue();
                }
            var images = new PDFRenderer(doc);
            for (int i = 0; i < doc.getNumberOfPages(); i++)
                ImageIO.write(
                        images.renderImageWithDPI(i, 110), "png", new File(dir.toFile(), "page-" + (i + 1) + ".png"));
        }
    }

    @Test
    void lettersFetchNothingFromOutside() throws Exception {
        var hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/probe.png";
            String body = "Dear Sir,\n\n<img src=\"" + url + "\"/> <link rel=\"stylesheet\" href=\"" + url + "\"/>"
                    + " url(" + url + ") @import \"" + url + "\";\n\nYours faithfully,\nHR";
            byte[] pdf = renderer.render(new Content("Service letter", "", body, LocalDate.now(), REF, 1));
            assertThat(renderer.verify(pdf, REF, 1).text()).contains("<img src=");
            assertThat(hits).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unprintableTextAndLeftoverPlaceholdersAreRefused() {
        // Sinhala and Arabic need shaping this renderer does not do; CJK is not in the bundled font.
        assertThat(renderer.unsupported("Nimal පෙරේරා", false)).hasSize(5).allMatch(c -> c.startsWith("U+0D"));
        assertThat(renderer.unsupported("سلام", false)).isNotEmpty();
        assertThat(renderer.unsupported("山田", false)).hasSize(2);
        assertThat(renderer.unsupported("Ünïcödé Ωμέγα Жж", false)).isEmpty();
        assertThatThrownBy(() -> renderer.render(new Content("Service letter", "", "Dear 山田", LocalDate.now(), REF, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> renderer.render(
                        new Content("Service letter", "", "Dear {{employee.fullName}}", LocalDate.now(), REF, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("employee.fullName");
    }

    @Test
    void storedBytesThatAreNotThisLettersPdfFailVerification() {
        byte[] pdf = renderer.render(new Content("Service letter", "", "Dear Sir,\n\nText.", LocalDate.now(), REF, 2));
        assertThatThrownBy(() -> renderer.verify(pdf, UUID.randomUUID().toString(), 2))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> renderer.verify(pdf, REF, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> renderer.verify("not a pdf".getBytes(), REF, 2))
                .isInstanceOf(IllegalStateException.class);
    }
}
