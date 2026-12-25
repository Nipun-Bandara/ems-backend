package com.ems.document_service.letter.issue;

import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.FontStyle;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceControlPriority;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

/**
 * Turns an approved draft's text into a PDF with the server-owned layout {@value #LAYOUT_VERSION}
 * and the bundled DejaVu Sans fonts.
 *
 * <ul>
 *   <li>Letter text is escaped and placed as paragraphs only: it cannot add markup, styles,
 *       links or images.
 *   <li>Every external resource (URLs, files, fonts, images, stylesheets) is refused by the
 *       renderer, and the layout has no base URI, so nothing is fetched.
 *   <li>Text is checked against the bundled fonts first ({@link #unsupported}): a character the
 *       fonts cannot print, or a script that needs shaping this renderer does not do, is refused
 *       instead of silently printing a blank box.
 * </ul>
 */
@Component
public class LetterPdfRenderer {
    public static final int LAYOUT_VERSION = 1;
    public static final String RENDERER = "openhtmltopdf 1.4.1 / letter layout v" + LAYOUT_VERSION;
    static final String FONT_FAMILY = "Letter Sans";
    private static final DateTimeFormatter LETTER_DATE = DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.UK);
    private static final Pattern TOKEN = Pattern.compile("\\$\\{([a-zA-Z]+)}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z.]+)\\s*}}");
    /** Scripts DejaVu Sans covers and that need no contextual shaping. */
    private static final Set<Character.UnicodeScript> SCRIPTS = EnumSet.of(
            Character.UnicodeScript.LATIN,
            Character.UnicodeScript.GREEK,
            Character.UnicodeScript.CYRILLIC,
            Character.UnicodeScript.COMMON,
            Character.UnicodeScript.INHERITED);

    /** What goes on the page. All values are plain text. */
    public record Content(
            String title, String organisation, String body, LocalDate letterDate, String reference, int draftVersion) {}

    public record Verified(int pages, String text) {}

    private final String layout;
    private final byte[] regular;
    private final byte[] bold;
    private final TrueTypeFont regularGlyphs;
    private final TrueTypeFont boldGlyphs;

    public LetterPdfRenderer() {
        layout = new String(resource("letters/pdf/letter-v" + LAYOUT_VERSION + ".xhtml"), StandardCharsets.UTF_8);
        regular = resource("letters/fonts/DejaVuSans.ttf");
        bold = resource("letters/fonts/DejaVuSans-Bold.ttf");
        try {
            regularGlyphs = new TTFParser().parse(new RandomAccessReadBuffer(regular));
            boldGlyphs = new TTFParser().parse(new RandomAccessReadBuffer(bold));
        } catch (IOException e) {
            throw new UncheckedIOException("Bundled letter fonts cannot be read", e);
        }
    }

    /**
     * Characters in {@code text} that cannot be printed (sorted, at most 10, as "U+XXXX c").
     * Empty means the text is printable with the bundled fonts.
     */
    public List<String> unsupported(String text, boolean boldToo) {
        var bad = new TreeSet<Integer>();
        try {
            var regularMap = regularGlyphs.getUnicodeCmapLookup();
            var boldMap = boldToo ? boldGlyphs.getUnicodeCmapLookup() : null;
            text.codePoints().forEach(cp -> {
                if (cp == '\n' || cp == '\t') return;
                boolean ok = SCRIPTS.contains(Character.UnicodeScript.of(cp))
                        && !Character.isISOControl(cp)
                        && regularMap.getGlyphId(cp) != 0
                        && (boldMap == null || Character.isWhitespace(cp) || boldMap.getGlyphId(cp) != 0);
                if (!ok) bad.add(cp);
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bad.stream()
                .limit(10)
                .map(cp -> "U+%04X %s"
                        .formatted(cp, Character.isISOControl(cp) ? "" : Character.toString(cp))
                        .strip())
                .toList();
    }

    /** Placeholders left in the body other than the letter date, which the renderer fills. */
    public static List<String> unresolved(String body) {
        var left = new ArrayList<String>();
        Matcher m = PLACEHOLDER.matcher(body);
        while (m.find()) if (!m.group(1).equals("letter.date")) left.add(m.group(1));
        return left;
    }

    /** The full printable text of a letter, for {@link #unsupported}. */
    public static String printable(Content c) {
        return c.title() + "\n" + c.organisation() + "\n" + fill(c);
    }

    public byte[] render(Content c) {
        if (!unresolved(c.body()).isEmpty())
            throw new IllegalArgumentException("The draft still has placeholders: " + unresolved(c.body()));
        var problems = unsupported(printable(c), false);
        if (!problems.isEmpty() || !unsupported(c.organisation(), true).isEmpty())
            throw new IllegalArgumentException("Characters the letter fonts cannot print: " + problems);
        var values = new HashMap<String, String>();
        values.put("title", escape(c.title()));
        values.put("reference", escape(c.reference()));
        values.put("draftVersion", Integer.toString(c.draftVersion()));
        values.put("preparedOn", escape(LETTER_DATE.format(c.letterDate())));
        values.put(
                "letterhead",
                c.organisation().isBlank()
                        ? ""
                        : "<div class=\"letterhead\"><div class=\"organisation\">" + escape(c.organisation())
                                + "</div></div>");
        values.put("paragraphs", paragraphs(fill(c)));
        String html = substitute(layout, values);
        var out = new ByteArrayOutputStream();
        try {
            new PdfRendererBuilder()
                    .useFastMode()
                    .withHtmlContent(html, null)
                    .useFont(() -> new ByteArrayInputStream(regular), FONT_FAMILY, 400, FontStyle.NORMAL, true)
                    .useFont(() -> new ByteArrayInputStream(bold), FONT_FAMILY, 700, FontStyle.NORMAL, true)
                    // Nothing outside this document may be loaded, before or after URI resolution.
                    .useExternalResourceAccessControl(
                            (uri, type) -> false, ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI)
                    .useExternalResourceAccessControl(
                            (uri, type) -> false, ExternalResourceControlPriority.RUN_AFTER_RESOLVING_URI)
                    .useUriResolver((base, uri) -> null)
                    .withProducer(RENDERER)
                    .toStream(out)
                    .run();
        } catch (IOException e) {
            throw new UncheckedIOException("PDF rendering failed", e);
        }
        return out.toByteArray();
    }

    /**
     * Parses stored bytes as a PDF and checks they carry this letter's reference and draft version
     * on every page, so a stored object can be matched to the render it claims to be.
     */
    public Verified verify(byte[] pdf, String reference, int draftVersion) {
        try (var doc = Loader.loadPDF(pdf)) {
            int pages = doc.getNumberOfPages();
            if (pages < 1) throw new IllegalStateException("The PDF has no pages");
            String text = new PDFTextStripper().getText(doc);
            String marker = "Reference " + reference + " · Draft v" + draftVersion;
            int count = text.split(Pattern.quote(marker), -1).length - 1;
            if (count != pages)
                throw new IllegalStateException("The PDF does not carry this letter's reference on every page");
            return new Verified(pages, text);
        } catch (IOException e) {
            throw new IllegalStateException("The stored file is not a readable PDF");
        }
    }

    private static String fill(Content c) {
        return c.body().replaceAll("\\{\\{\\s*letter\\.date\\s*}}", LETTER_DATE.format(c.letterDate()));
    }

    /** Blank lines separate paragraphs; single line breaks stay line breaks. */
    static String paragraphs(String text) {
        var sb = new StringBuilder();
        for (String para : text.replace("\r\n", "\n").strip().split("\n\\s*\n")) {
            if (para.isBlank()) continue;
            sb.append("<p>");
            String[] lines = para.strip().split("\n");
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) sb.append("<br/>");
                sb.append(escape(lines[i].strip()));
            }
            sb.append("</p>\n");
        }
        return sb.toString();
    }

    static String escape(String s) {
        var sb = new StringBuilder(s.length() + 16);
        s.codePoints().forEach(cp -> {
            switch (cp) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.appendCodePoint(cp);
            }
        });
        return sb.toString();
    }

    /** One pass: values are already escaped and are never scanned for tokens again. */
    private static String substitute(String template, Map<String, String> values) {
        Matcher m = TOKEN.matcher(template);
        var sb = new StringBuilder();
        while (m.find()) {
            String v = values.get(m.group(1));
            if (v == null) throw new IllegalStateException("Unknown layout token " + m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static byte[] resource(String path) {
        try (InputStream in = LetterPdfRenderer.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing bundled resource " + path);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
