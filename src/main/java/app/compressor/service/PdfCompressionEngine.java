package app.compressor.service;

import app.compressor.interfaces.CompressionConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDContentStream;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.*;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.color.PDCalGray;
import org.apache.pdfbox.pdmodel.graphics.color.PDColorSpace;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceGray;
import org.apache.pdfbox.pdmodel.graphics.color.PDICCBased;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.util.Matrix;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;


@ApplicationScoped
public class PdfCompressionEngine {


    public static final int PASS_NONE = -1;

    static {
        System.setProperty("java.awt.headless", "true");
    }


    public record Result(byte[] bytes, long originalSize, int pass, boolean targetMet) {
        public double ratio() {
            return bytes.length == 0 ? 0.0 : (double) originalSize / bytes.length;
        }
    }

    public static class InvalidPdfException extends RuntimeException {
        public InvalidPdfException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record Step(int dpi, float quality, boolean gray) { }

    private record Candidate(Path path, long size, int pass, int severity) { }

    private record Placement(COSStream stream, double dpi, double areaPts) { }

    private record Word(String text, int x, int y, int w, int h) { }

    private final CompressionConfig cfg;
    private volatile Boolean qpdfAvailable;
    private volatile Boolean tesseractAvailable;

    @Inject
    public PdfCompressionEngine(CompressionConfig cfg) {
        this.cfg = cfg;
    }

    public Result compress(Path input, long targetBytes) throws IOException {
        Path work = Files.createTempDirectory("pdfc-engine-");
        try {
            return new Run(input, work, targetBytes).execute();
        } finally {
            deleteRecursively(work);
        }
    }

    private final class Run {
        private final Path input;
        private final Path work;
        private final long target;
        private final long originalSize;
        private final long deadlineNanos;
        private final List<Candidate> candidates = new ArrayList<>();
        private final Map<Step, Candidate> stepCache = new HashMap<>();
        private final AtomicInteger seq = new AtomicInteger();

        Run(Path input, Path work, long target) throws IOException {
            this.input = input;
            this.work = work;
            this.target = target;
            this.originalSize = Files.size(input);
            this.deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(cfg.maxSeconds());
        }

        Result execute() throws IOException {
            Path base = pass0();                       // throws InvalidPdfException if unreadable
            if (!met()) {
                safely("pass 1", () -> pass1(base));
            }
            if (!met()) {
                safely("pass 2", () -> pass2(base));
            }
            if (!met()) {
                safely("pass 3", () -> pass3(base));
            }
            return finish();
        }


        private Path pass0() throws IOException {
            Path viaPdfBox = work.resolve("p0-pdfbox.pdf");
            PDDocument doc;
            try {
                doc = Loader.loadPDF(input.toFile());
            } catch (InvalidPasswordException e) {
                throw new InvalidPdfException("PDF is password protected", e);
            } catch (IOException | RuntimeException e) {
                throw new InvalidPdfException("PDF cannot be parsed: " + e.getMessage(), e);
            }
            try (doc) {
                stripMetadata(doc);
                doc.setAllSecurityToBeRemoved(true);
                doc.save(viaPdfBox.toFile(), CompressParameters.DEFAULT_COMPRESSION);
            }
            Candidate a = offer(viaPdfBox, 0, 0);
            Candidate best = a;

            if (qpdfAvailable()) {
                Path viaQpdf = work.resolve("p0-qpdf.pdf");
                if (runQpdf(viaPdfBox, viaQpdf)) {
                    Candidate b = offer(viaQpdf, 0, 0);
                    if (b.size() < best.size()) {
                        best = b;
                    }
                }
            }
            return best.path();
        }

        private void stripMetadata(PDDocument doc) {
            doc.getDocument().getTrailer().removeItem(COSName.INFO);
            doc.getDocumentCatalog().getCOSObject().removeItem(COSName.METADATA);
            for (PDPage page : doc.getPages()) {
                page.getCOSObject().removeItem(COSName.METADATA);
                page.getCOSObject().removeItem(COSName.getPDFName("Thumb"));
            }
        }


        private void pass1(Path base) throws IOException {
            Step step = new Step(cfg.pass1Dpi(), (float) cfg.pass1Quality(), false);
            render(base, step, 1, 1);
        }


        private void pass2(Path base) throws IOException {
            List<Step> ladder = buildLadder();
            int n = ladder.size();
            if (n == 0) {
                return;
            }

            Candidate floor = render(base, ladder.get(n - 1), 2, 10 + n - 1);
            if (floor == null || floor.size() > target) {
                return;
            }

            int lo = 0;
            int hi = n - 1;
            while (lo < hi && !expired()) {
                int mid = (lo + hi) >>> 1;
                Candidate c = render(base, ladder.get(mid), 2, 10 + mid);
                if (c == null) {
                    break;
                }
                if (c.size() <= target) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
        }

        private List<Step> buildLadder() {
            List<Step> steps = new ArrayList<>(parseSteps(cfg.searchSteps()));
            if (cfg.searchGrayscale() && !steps.isEmpty()) {
                Step last = steps.getLast();
                steps.add(new Step(last.dpi(), last.quality(), true));
                Step floor = new Step(cfg.minDpi(), (float) cfg.minQuality(), true);
                if (floor.dpi() < last.dpi() || floor.quality() < last.quality()) {
                    steps.add(floor);
                }
            }
            return steps;
        }


        private void pass3(Path base) throws IOException {
            Candidate smallest = candidates.stream().min(Comparator.comparingLong(Candidate::size)).orElse(null);
            if (smallest == null) {
                return;
            }
            Path src = smallest.path();
            TreeSet<Integer> flagged = findFlattenedPages(src);
            if (flagged.isEmpty()) {
                return;
            }
            List<Step> steps = parseSteps(cfg.rasterSteps());
            for (int i = 0; i < steps.size() && !expired(); i++) {
                Step step = steps.get(i);
                Path plain = work.resolve("p3-" + seq.incrementAndGet() + ".pdf");
                rasterize(base, src, flagged, step, plain, false);
                Candidate c = offer(plain, 3, 200 + i);
                if (c.size() <= target) {
                    if (cfg.ocrEnabled() && tesseractAvailable() && !expired()) {
                        Path ocr = work.resolve("p3-ocr-" + seq.incrementAndGet() + ".pdf");
                        rasterize(base, src, flagged, step, ocr, true);
                        offer(ocr, 3, 100 + i); // preferred over the plain variant when it still fits
                    }
                    return;
                }
            }
        }

        private TreeSet<Integer> findFlattenedPages(Path file) throws IOException {
            TreeSet<Integer> flagged = new TreeSet<>();
            try (PDDocument doc = Loader.loadPDF(file.toFile())) {
                int idx = 0;
                for (PDPage page : doc.getPages()) {
                    PDRectangle box = page.getCropBox();
                    double pageArea = (double) box.getWidth() * box.getHeight();
                    if (pageArea > 0) {
                        for (Placement p : scanPage(page)) {
                            boolean covers = p.areaPts() >= cfg.flattenedPageCoverage() * pageArea;
                            if (covers && p.stream().getLength() >= cfg.rasterMinImageBytes()) {
                                flagged.add(idx);
                                break;
                            }
                        }
                    }
                    idx++;
                }
            }
            return flagged;
        }


        private void rasterize(Path base, Path smallest, Set<Integer> pages, Step step, Path out, boolean ocr)
                throws IOException {
            try (PDDocument source = Loader.loadPDF(base.toFile());
                 PDDocument target = Loader.loadPDF(smallest.toFile())) {
                PDFRenderer renderer = new PDFRenderer(source);
                for (int idx : pages) {
                    if (expired() || idx >= target.getNumberOfPages() || idx >= source.getNumberOfPages()) {
                        break;
                    }
                    try {
                        BufferedImage img = renderer.renderImageWithDPI(idx, step.dpi(), ImageType.RGB);
                        List<Word> words = ocr ? ocrWords(img) : List.of();
                        replacePageWithImage(target, idx, img, step.quality(), words);
                    } catch (IOException | RuntimeException e) {

                    }
                }
                target.save(out.toFile(), CompressParameters.DEFAULT_COMPRESSION);
            }
        }

        private void replacePageWithImage(PDDocument doc, int idx, BufferedImage img, float quality, List<Word> words)
                throws IOException {
            PDPage page = doc.getPage(idx);
            PDRectangle crop = page.getCropBox();
            int rotation = ((page.getRotation() % 360) + 360) % 360;
            float w = crop.getWidth();
            float h = crop.getHeight();
            if (rotation == 90 || rotation == 270) { // the renderer already applied /Rotate
                float t = w;
                w = h;
                h = t;
            }
            PDImageXObject pdImage = JPEGFactory.createFromImage(doc, img, quality);

            PDRectangle box = new PDRectangle(w, h);
            page.getCOSObject().removeItem(COSName.CONTENTS);
            page.getCOSObject().removeItem(COSName.ANNOTS);
            page.getCOSObject().removeItem(COSName.TRIM_BOX);
            page.getCOSObject().removeItem(COSName.BLEED_BOX);
            page.getCOSObject().removeItem(COSName.ART_BOX);
            page.setResources(new PDResources());
            page.setMediaBox(box);
            page.setCropBox(box);
            page.setRotation(0);

            try (PDPageContentStream cs =
                         new PDPageContentStream(doc, page, PDPageContentStream.AppendMode.OVERWRITE, true, false)) {
                cs.drawImage(pdImage, 0, 0, w, h);
                if (!words.isEmpty()) {
                    addInvisibleText(cs, words, img.getWidth(), img.getHeight(), w, h);
                }
            }
        }

        // ---------------------------------------------------------- Image work


        private Candidate render(Path base, Step step, int pass, int severity) throws IOException {
            Candidate cached = stepCache.get(step);
            if (cached != null) {
                return cached;
            }
            if (expired()) {
                return null;
            }
            Path out = work.resolve("step-" + seq.incrementAndGet() + ".pdf");
            recompressImages(base, out, step);
            Candidate c = offer(out, pass, severity);
            stepCache.put(step, c);
            return c;
        }

        private void recompressImages(Path in, Path out, Step step) throws IOException {
            try (PDDocument doc = Loader.loadPDF(in.toFile())) {
                Map<COSStream, Double> minDpi = new IdentityHashMap<>();
                for (PDPage page : doc.getPages()) {
                    for (Placement p : scanPage(page)) {
                        minDpi.merge(p.stream(), p.dpi(), Math::min);
                    }
                }
                Map<COSStream, PDImageXObject> images = new IdentityHashMap<>();
                Set<COSStream> visitedForms = Collections.newSetFromMap(new IdentityHashMap<>());
                for (PDPage page : doc.getPages()) {
                    collectImages(page.getResources(), images, visitedForms);
                }
                for (PDImageXObject img : images.values()) {
                    if (expired()) {
                        break;
                    }
                    try {
                        reencode(img, step, minDpi.getOrDefault(img.getCOSObject(), Double.NaN));
                    } catch (IOException | RuntimeException e) {

                    }
                }
                doc.save(out.toFile(), CompressParameters.DEFAULT_COMPRESSION);
            }
        }

        private void collectImages(PDResources res, Map<COSStream, PDImageXObject> out, Set<COSStream> forms)
                throws IOException {
            if (res == null) {
                return;
            }
            for (COSName name : res.getXObjectNames()) {
                PDXObject x = res.getXObject(name);
                if (x instanceof PDImageXObject img) {
                    out.putIfAbsent(img.getCOSObject(), img);
                } else if (x instanceof PDFormXObject form && forms.add(form.getCOSObject())) {
                    collectImages(form.getResources(), out, forms);
                }
            }
        }


        private void reencode(PDImageXObject img, Step step, double effectiveDpi) throws IOException {
            COSStream s = img.getCOSObject();
            if (img.isStencil()) {
                return;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            if (w <= 0 || h <= 0 || (long) w * h > cfg.maxImagePixels()) {
                return;
            }
            if (img.getBitsPerComponent() == 1) {
                return;
            }
            List<COSName> filters = img.getStream().getFilters();
            if (filters.contains(COSName.JBIG2_DECODE) || filters.contains(COSName.CCITTFAX_DECODE)
                    || filters.contains(COSName.JPX_DECODE)) {
                return;
            }
            if (s.getDictionaryObject(COSName.MASK) instanceof COSArray) { // colour-key mask: DCT would break it
                return;
            }
            PDImageXObject softMask = img.getSoftMask();
            if (softMask != null && softMask.getCOSObject().containsKey(COSName.getPDFName("Matte"))) {
                return;
            }

            double scale = 1.0;
            if (!Double.isNaN(effectiveDpi) && effectiveDpi > step.dpi()) {
                scale = step.dpi() / effectiveDpi;
            }
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));

            long bytes = s.getLength();
            if (bytes >= cfg.imageMinBytes() && Math.max(w, h) >= cfg.imageMinDimension()) {
                boolean gray = step.gray() || isSingleChannel(img.getColorSpace());
                BufferedImage src = img.getOpaqueImage();
                BufferedImage prepared = prepare(src, nw, nh, gray);
                byte[] jpeg = encodeJpeg(prepared, step.quality());
                if (jpeg.length < bytes * 0.9) { // require a real gain, avoid pointless generation loss
                    try (OutputStream os = s.createRawOutputStream()) {
                        os.write(jpeg);
                    }
                    s.setItem(COSName.FILTER, COSName.DCT_DECODE);
                    s.removeItem(COSName.DECODE_PARMS);
                    s.removeItem(COSName.DECODE);
                    s.removeItem(COSName.METADATA);
                    s.setInt(COSName.WIDTH, nw);
                    s.setInt(COSName.HEIGHT, nh);
                    s.setInt(COSName.BITS_PER_COMPONENT, 8);
                    s.setItem(COSName.COLORSPACE, gray ? COSName.DEVICEGRAY : COSName.DEVICERGB);
                }
            }
            if (softMask != null && scale < 0.999) {
                shrinkSoftMask(softMask, scale);
            }
        }

        /** Alpha channels stay lossless (Flate) but are downscaled together with their image. */
        private void shrinkSoftMask(PDImageXObject mask, double scale) throws IOException {
            COSStream s = mask.getCOSObject();
            int w = mask.getWidth();
            int h = mask.getHeight();
            if (w <= 0 || h <= 0 || (long) w * h > cfg.maxImagePixels() || s.getLength() < cfg.imageMinBytes()) {
                return;
            }
            if (s.containsKey(COSName.DECODE)) {
                return;
            }
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));
            BufferedImage gray = toGray(resize(mask.getOpaqueImage(), nw, nh));
            byte[] raw = new byte[nw * nh];
            gray.getRaster().getDataElements(0, 0, nw, nh, raw);
            byte[] deflated = deflate(raw);
            if (deflated.length < s.getLength() * 0.9) {
                try (OutputStream os = s.createRawOutputStream()) {
                    os.write(deflated);
                }
                s.setItem(COSName.FILTER, COSName.FLATE_DECODE);
                s.removeItem(COSName.DECODE_PARMS);
                s.setInt(COSName.WIDTH, nw);
                s.setInt(COSName.HEIGHT, nh);
                s.setInt(COSName.BITS_PER_COMPONENT, 8);
                s.setItem(COSName.COLORSPACE, COSName.DEVICEGRAY);
            }
        }

        // ------------------------------------------------------ Placement scan

        /**
         * Walks a page's content stream (and nested forms) tracking the CTM, so we know how large each image
         * is drawn and therefore its effective DPI and how much of the page it covers.
         */
        private List<Placement> scanPage(PDPage page) {
            List<Placement> out = new ArrayList<>();
            try {
                scanContent(page, page.getResources(), new Matrix(), out,
                        Collections.newSetFromMap(new IdentityHashMap<>()), 0);
            } catch (IOException | RuntimeException e) {

            }
            return out;
        }

        private void scanContent(PDContentStream content, PDResources res, Matrix start, List<Placement> out,
                                 Set<COSStream> activeForms, int depth) throws IOException {
            if (res == null || depth > 8) {
                return;
            }
            List<Object> tokens = new PDFStreamParser(content).parse();
            Deque<Matrix> stack = new ArrayDeque<>();
            Matrix ctm = start.clone();
            List<COSBase> operands = new ArrayList<>();
            for (Object token : tokens) {
                if (token instanceof Operator op) {
                    switch (op.getName()) {
                        case "q" -> stack.push(ctm.clone());
                        case "Q" -> {
                            if (!stack.isEmpty()) {
                                ctm = stack.pop();
                            }
                        }
                        case "cm" -> {
                            if (operands.size() >= 6 && operands.subList(operands.size() - 6, operands.size())
                                    .stream().allMatch(t -> t instanceof COSNumber)) {
                                int o = operands.size() - 6;
                                ctm.concatenate(new Matrix(
                                        ((COSNumber) operands.get(o)).floatValue(),
                                        ((COSNumber) operands.get(o + 1)).floatValue(),
                                        ((COSNumber) operands.get(o + 2)).floatValue(),
                                        ((COSNumber) operands.get(o + 3)).floatValue(),
                                        ((COSNumber) operands.get(o + 4)).floatValue(),
                                        ((COSNumber) operands.get(o + 5)).floatValue()));
                            }
                        }
                        case "Do" -> {
                            if (!operands.isEmpty() && operands.getLast() instanceof COSName name) {
                                PDXObject x = res.getXObject(name);
                                if (x instanceof PDImageXObject img) {
                                    addPlacement(img, ctm, out);
                                } else if (x instanceof PDFormXObject form && activeForms.add(form.getCOSObject())) {
                                    Matrix fm = ctm.clone();
                                    fm.concatenate(form.getMatrix());
                                    scanContent(form, form.getResources() != null ? form.getResources() : res,
                                            fm, out, activeForms, depth + 1);
                                    activeForms.remove(form.getCOSObject());
                                }
                            }
                        }
                        default -> { }
                    }
                    operands.clear();
                } else if (token instanceof COSBase base) {
                    operands.add(base);
                }
            }
        }

        private void addPlacement(PDImageXObject img, Matrix ctm, List<Placement> out) {
            double wPts = Math.hypot(ctm.getValue(0, 0), ctm.getValue(0, 1));
            double hPts = Math.hypot(ctm.getValue(1, 0), ctm.getValue(1, 1));
            if (wPts < 1e-3 || hPts < 1e-3 || img.getWidth() <= 0 || img.getHeight() <= 0) {
                return;
            }
            double dpi = Math.min(img.getWidth() / (wPts / 72.0), img.getHeight() / (hPts / 72.0));
            out.add(new Placement(img.getCOSObject(), dpi, wPts * hPts));
        }

        // ------------------------------------------------------ OCR (optional)

        private List<Word> ocrWords(BufferedImage img) {
            int id = seq.incrementAndGet();
            Path png = work.resolve("ocr-" + id + ".png");
            Path outBase = work.resolve("ocr-" + id);
            try {
                ImageIO.write(img, "png", png.toFile());
                int exit = runBounded(List.of(cfg.tesseractPath(), png.toString(), outBase.toString(),
                        "-l", cfg.ocrLanguage(), "tsv"), work);
                Path tsv = work.resolve("ocr-" + id + ".tsv");
                if (exit != 0 || !Files.exists(tsv)) {
                    return List.of();
                }
                List<Word> words = new ArrayList<>();
                for (String line : Files.readAllLines(tsv, StandardCharsets.UTF_8)) {
                    String[] c = line.split("\t", -1);
                    if (c.length < 12 || !"5".equals(c[0])) {
                        continue;
                    }
                    try {
                        double conf = Double.parseDouble(c[10]);
                        String text = c[11].strip();
                        if (conf >= 30 && !text.isEmpty()) {
                            words.add(new Word(text, Integer.parseInt(c[6]), Integer.parseInt(c[7]),
                                    Integer.parseInt(c[8]), Integer.parseInt(c[9])));
                        }
                    } catch (NumberFormatException ignored) {
                        // header or malformed row
                    }
                }
                return words;
            } catch (IOException e) {

                return List.of();
            }
        }

        private void addInvisibleText(PDPageContentStream cs, List<Word> words, int imgW, int imgH,
                                      float pageW, float pageH) throws IOException {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            float sx = pageW / imgW;
            float sy = pageH / imgH;
            cs.beginText();
            cs.setRenderingMode(RenderingMode.NEITHER);
            for (Word wd : words) {
                try {
                    float size = Math.max(1f, wd.h() * sy);
                    float natural = font.getStringWidth(wd.text()) / 1000f * size;
                    if (natural <= 0) {
                        continue;
                    }
                    float xScale = (wd.w() * sx) / natural;
                    float x = wd.x() * sx;
                    float y = pageH - (wd.y() + wd.h()) * sy + 0.2f * wd.h() * sy;
                    cs.setFont(font, size);
                    cs.setTextMatrix(new Matrix(xScale, 0, 0, 1, x, y));
                    cs.showText(wd.text());
                } catch (IllegalArgumentException | IOException e) {
                    // glyph not encodable in WinAnsi: skip this word
                }
            }
            cs.endText();
        }

        // -------------------------------------------------- Candidate handling

        private Candidate offer(Path path, int pass, int severity) throws IOException {
            Candidate c = new Candidate(path, Files.size(path), pass, severity);
            candidates.add(c);
            return c;
        }

        private boolean met() {
            return candidates.stream().anyMatch(c -> c.size() <= target);
        }

        private Result finish() throws IOException {
            Candidate chosen = candidates.stream().filter(c -> c.size() <= target)
                    .min(Comparator.comparingInt(Candidate::severity).thenComparingLong(Candidate::size))
                    .orElseGet(() -> candidates.stream().min(Comparator.comparingLong(Candidate::size)).orElse(null));
            if (chosen == null || chosen.size() >= originalSize) {
                return new Result(Files.readAllBytes(input), originalSize, PASS_NONE, originalSize <= target);
            }
            return new Result(Files.readAllBytes(chosen.path()), originalSize, chosen.pass(), chosen.size() <= target);
        }

        private boolean expired() {
            return System.nanoTime() - deadlineNanos > 0;
        }

        // ----------------------------------------------------- External tools

        private boolean runQpdf(Path in, Path out) {
            String qpdf = cfg.qpdfPath();
            List<String> full = List.of(qpdf, "--linearize", "--object-streams=generate", "--compress-streams=y",
                    "--recompress-flate", "--compression-level=9", in.toString(), out.toString());
            List<String> basic = List.of(qpdf, "--linearize", "--object-streams=generate", "--compress-streams=y",
                    in.toString(), out.toString());
            for (List<String> cmd : List.of(full, basic)) {
                int exit = runBounded(cmd, work);
                // 0 = ok, 3 = ok with warnings (output is still written)
                if ((exit == 0 || exit == 3) && fileNotEmpty(out)) {
                    return true;
                }
                deleteQuietly(out);
            }
            return false;
        }

        private int runBounded(List<String> cmd, Path dir) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            long timeoutMs = Math.min(TimeUnit.SECONDS.toMillis(cfg.processTimeoutSeconds()), remainingMs);
            return PdfCompressionEngine.runProcess(cmd, dir, timeoutMs);
        }

        private void safely(String name, IoTask task) {
            try {
                task.run();
            } catch (IOException | RuntimeException e) {

            }
        }
    }

    @FunctionalInterface
    private interface IoTask {
        void run() throws IOException;
    }

    // =====================================================================
    // Tool availability
    // =====================================================================

    private boolean qpdfAvailable() {
        Boolean v = qpdfAvailable;
        if (v == null) {
            v = probe(cfg.qpdfPath(), "--version");
            qpdfAvailable = v;

        }
        return v;
    }

    private boolean tesseractAvailable() {
        Boolean v = tesseractAvailable;
        if (v == null) {
            v = probe(cfg.tesseractPath(), "--version");
            tesseractAvailable = v;

        }
        return v;
    }

    private static boolean probe(String exe, String arg) {
        return runProcess(List.of(exe, arg), null, 5_000) == 0;
    }

    /**
     * Runs a process with a hard timeout. Output is discarded (never piped), stdin is closed.
     * Returns the exit code, or a negative value for timeout / launch failure.
     */
    static int runProcess(List<String> cmd, Path dir, long timeoutMs) {
        if (timeoutMs <= 0) {
            return -2;
        }
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            if (dir != null) {
                pb.directory(dir.toFile());
            }
            p = pb.start();
            p.getOutputStream().close();
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                kill(p);
                return -1;
            }
            return p.exitValue();
        } catch (IOException e) {
            return -3; // executable missing or not runnable
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -4;
        } finally {
            if (p != null && p.isAlive()) {
                kill(p);
            }
        }
    }

    private static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
        try {
            p.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // =====================================================================
    // Static helpers
    // =====================================================================

    private List<Step> parseSteps(List<String> raw) {
        List<Step> steps = new ArrayList<>();
        for (String entry : raw) {
            String[] p = entry.trim().split(":");
            if (p.length != 2) {

                continue;
            }
            try {
                int dpi = Math.max(cfg.minDpi(), Integer.parseInt(p[0].trim()));
                float q = (float) Math.max(cfg.minQuality(), Math.min(0.95, Double.parseDouble(p[1].trim())));
                steps.add(new Step(dpi, q, false));
            } catch (NumberFormatException e) {

            }
        }
        return steps.stream()
                .distinct()
                .sorted(Comparator.comparingInt(Step::dpi).reversed().thenComparing(Comparator.comparingDouble(
                        (Step s) -> s.quality()).reversed()))
                .toList();
    }

    private static boolean isSingleChannel(PDColorSpace cs) {
        return cs instanceof PDDeviceGray || cs instanceof PDCalGray
                || (cs instanceof PDICCBased && cs.getNumberOfComponents() == 1);
    }

    private static BufferedImage prepare(BufferedImage src, int w, int h, boolean gray) {
        BufferedImage scaled = (w == src.getWidth() && h == src.getHeight()) ? src : resize(src, w, h);
        return gray ? toGray(scaled) : toRgb(scaled);
    }

    /** Progressive halving + bicubic keeps quality high for large reductions. */
    private static BufferedImage resize(BufferedImage src, int w, int h) {
        BufferedImage cur = toRgb(src);
        int cw = cur.getWidth();
        int ch = cur.getHeight();
        while (cw / 2 >= w && ch / 2 >= h) {
            cw /= 2;
            ch /= 2;
            cur = scaleOnce(cur, cw, ch);
        }
        if (cw != w || ch != h) {
            cur = scaleOnce(cur, w, h);
        }
        return cur;
    }

    private static BufferedImage scaleOnce(BufferedImage src, int w, int h) {
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    /** Opaque TYPE_INT_RGB copy. TYPE_BYTE_GRAY is copied sample-by-sample (Java's gray colour model shifts tones). */
    private static BufferedImage toRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        if (src.getType() == BufferedImage.TYPE_BYTE_GRAY) {
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int g = src.getRaster().getSample(x, y, 0);
                    row[x] = (g << 16) | (g << 8) | g;
                }
                dst.setRGB(0, y, w, 1, row, 0, w);
            }
            return dst;
        }
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    private static BufferedImage toGray(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_BYTE_GRAY) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        int[] row = new int[w];
        int[] out = new int[w];
        for (int y = 0; y < h; y++) {
            src.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int p = row[x];
                out[x] = (77 * ((p >> 16) & 0xFF) + 151 * ((p >> 8) & 0xFF) + 28 * (p & 0xFF)) >> 8;
            }
            dst.getRaster().setSamples(0, y, w, 1, 0, out);
        }
        return dst;
    }

    private static byte[] encodeJpeg(BufferedImage img, float quality) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(img, null, null), param);
            }
            return bos.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    private static byte[] deflate(byte[] raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(1024, raw.length / 4));
        Deflater deflater = new Deflater(9);
        try (DeflaterOutputStream out = new DeflaterOutputStream(bos, deflater)) {
            out.write(raw);
        } finally {
            deflater.end();
        }
        return bos.toByteArray();
    }

    private static boolean fileNotEmpty(Path p) {
        try {
            return Files.exists(p) && Files.size(p) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // best effort
        }
    }

    /** Recursively deletes a directory; never throws. */
    public static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    deleteQuietly(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) {
                    deleteQuietly(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {

        }
    }
}
