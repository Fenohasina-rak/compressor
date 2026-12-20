package app.compressor.interfaces;


import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.util.List;

@ConfigMapping(prefix = "pdf.compression")
public interface CompressionConfig {

    @WithDefault("512000")
    long targetBytes();
    
    @WithDefault("52428800")
    long maxInputBytes();

    @WithDefault("20000")
    long imageMinBytes();

    @WithDefault("96")
    int imageMinDimension();

    @WithDefault("60000000")
    long maxImagePixels();

    @WithDefault("200")
    int pass1Dpi();

    @WithDefault("0.82")
    double pass1Quality();

    @WithDefault("150:0.70,110:0.55,85:0.40")
    List<String> searchSteps();

    @WithDefault("false")
    boolean searchGrayscale();

    @WithDefault("72")
    int minDpi();

    @WithDefault("0.25")
    double minQuality();

    @WithDefault("0.5")
    double flattenedPageCoverage();

    @WithDefault("150000")
    long rasterMinImageBytes();

    @WithDefault("110:0.60,90:0.50,72:0.40")
    List<String> rasterSteps();

    @WithDefault("true")
    boolean ocrEnabled();

    @WithDefault("eng")
    String ocrLanguage();


    @WithDefault("qpdf")
    String qpdfPath();

    @WithDefault("tesseract")
    String tesseractPath();

    @WithDefault("30")
    int processTimeoutSeconds();

    @WithDefault("120")
    int maxSeconds();

    @WithDefault("2")
    int maxConcurrent();
}
