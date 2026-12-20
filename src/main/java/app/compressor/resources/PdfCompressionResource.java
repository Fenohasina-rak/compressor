package app.compressor.resources;

import app.compressor.interfaces.CompressionConfig;
import app.compressor.service.PdfCompressionEngine;
import io.smallrye.common.annotation.Blocking;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Path("/api/pdf")
public class PdfCompressionResource {

    private static final Logger LOG = Logger.getLogger(PdfCompressionResource.class);
    private static final String PDF = "application/pdf";
    private static final byte[] MAGIC = {'%', 'P', 'D', 'F', '-'};

    @Inject
    CompressionConfig config;

    @Inject
    PdfCompressionEngine engine;

    private Semaphore permits;

    @PostConstruct
    void init() {
        permits = new Semaphore(Math.max(1, config.maxConcurrent()), true);
    }

    /** Raw body variant: {@code Content-Type: application/pdf}. */
    @POST
    @Path("/compress")
    @Consumes(PDF)
    @Produces(PDF)
    @Blocking
    public Response compressRaw(@QueryParam("targetBytes") String targetBytes, InputStream body) {
        java.nio.file.Path dir = null;
        try {
            dir = Files.createTempDirectory("pdfc-req-");
            java.nio.file.Path in = dir.resolve("input.pdf");
            long n = spool(body, in, config.maxInputBytes());
            if (n < 0) {
                return error(413, "PDF exceeds the maximum accepted size of " + config.maxInputBytes() + " bytes");
            }
            return process(in, targetBytes);
        } catch (IOException e) {
            LOG.error("Failed to read request body", e);
            return error(500, "Could not read the request body");
        } finally {
            PdfCompressionEngine.deleteRecursively(dir);
        }
    }

    /** Multipart variant: part {@code file} must be a *.pdf. */
    @POST
    @Path("/compress")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Produces(PDF)
    @Blocking
    public Response compressMultipart(@QueryParam("targetBytes") String targetBytes,
                                      @RestForm("file") FileUpload file) {
        if (file == null || file.uploadedFile() == null) {
            return error(400, "Multipart part 'file' is required");
        }
        String name = file.fileName() == null ? "" : file.fileName().toLowerCase(Locale.ROOT);
        String type = file.contentType() == null ? "" : file.contentType().toLowerCase(Locale.ROOT);
        boolean typeOk = type.startsWith(PDF) || type.startsWith("application/x-pdf")
                || type.startsWith("application/octet-stream");
        if (!name.endsWith(".pdf") || !typeOk) {
            return error(415, "Only PDF files are accepted (*.pdf, application/pdf)");
        }
        return process(file.uploadedFile(), targetBytes); // Quarkus deletes the upload when the request ends
    }

    // ------------------------------------------------------------------

    private Response process(java.nio.file.Path in, String targetParam) {
        Long target = parseTarget(targetParam);
        if (target == null) {
            return error(400, "targetBytes must be an integer between 1 and " + config.maxInputBytes());
        }
        try {
            long size = Files.size(in);
            if (size == 0) {
                return error(400, "Empty request body");
            }
            if (size > config.maxInputBytes()) {
                return error(413, "PDF exceeds the maximum accepted size of " + config.maxInputBytes() + " bytes");
            }
            if (!hasPdfHeader(in)) {
                return error(400, "Not a PDF: the %PDF- header is missing");
            }

            PdfCompressionEngine.Result result;
            if (!permits.tryAcquire(30, TimeUnit.SECONDS)) {
                return error(503, "Server is busy, please retry shortly");
            }
            try {
                result = engine.compress(in, target);
            } finally {
                permits.release();
            }
            return Response.ok(result.bytes(), PDF)
                    .header("Content-Disposition", "attachment; filename=\"compressed.pdf\"")
                    .header("X-Compression-Ratio", String.format(Locale.ROOT, "%.2f", result.ratio()))
                    .header("X-Compression-Pass", result.pass() < 0 ? "none" : Integer.toString(result.pass()))
                    .header("X-Original-Size", result.originalSize())
                    .header("X-Compressed-Size", result.bytes().length)
                    .header("X-Target-Bytes", target)
                    .header("X-Target-Met", result.targetMet())
                    .build();
        } catch (PdfCompressionEngine.InvalidPdfException e) {
            LOG.debugf("Rejected unreadable PDF: %s", e.getMessage());
            return error(422, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(503, "Request interrupted");
        } catch (IOException | RuntimeException e) {
            LOG.error("Compression failed", e);
            return error(500, "Compression failed");
        }
    }

    private Long parseTarget(String raw) {
        if (raw == null || raw.isBlank()) {
            return config.targetBytes();
        }
        try {
            long v = Long.parseLong(raw.trim());
            return (v >= 1 && v <= config.maxInputBytes()) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean hasPdfHeader(java.nio.file.Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(MAGIC.length);
            return java.util.Arrays.equals(head, MAGIC);
        }
    }

    /** Copies at most {@code max} bytes; returns the byte count, or -1 if the limit was exceeded. */
    private static long spool(InputStream in, java.nio.file.Path dest, long max) throws IOException {
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(dest)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > max) {
                    return -1;
                }
                out.write(buf, 0, n);
            }
        }
        return total;
    }

    private static Response error(int status, String message) {
        return Response.status(status).type(MediaType.TEXT_PLAIN_TYPE).entity(message).build();
    }
}
