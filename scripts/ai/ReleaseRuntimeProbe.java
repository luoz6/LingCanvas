import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.KeyStore;
import java.time.ZoneId;
import java.util.Arrays;
import javax.imageio.ImageIO;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

public class ReleaseRuntimeProbe {
    public static void main(String[] args) throws Exception {
        if (!GraphicsEnvironment.isHeadless() || !ZoneId.systemDefault().getId().equals("UTC")) {
            throw new IllegalStateException("Expected headless rendering in UTC");
        }
        if (!Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames())
                .contains("DejaVu Sans")) {
            throw new IllegalStateException("Expected DejaVu Sans to be available");
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init((KeyStore) null);
        if (Arrays.stream(trust.getTrustManagers()).noneMatch(manager ->
                manager instanceof X509TrustManager x509 && x509.getAcceptedIssuers().length > 0)) {
            throw new IllegalStateException("CA trust store is empty");
        }
        var image = new BufferedImage(64, 32, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setFont(new Font("DejaVu Sans", Font.PLAIN, 12));
            graphics.drawString("LingCanvas", 2, 16);
        } finally {
            graphics.dispose();
        }
        for (String format : new String[] {"png", "jpeg"}) {
            var encoded = new ByteArrayOutputStream();
            if (!ImageIO.write(image, format, encoded)) {
                throw new IllegalStateException("Missing encoder for " + format);
            }
            var decoded = ImageIO.read(new ByteArrayInputStream(encoded.toByteArray()));
            if (decoded == null || decoded.getWidth() != 64 || decoded.getHeight() != 32) {
                throw new IllegalStateException("Image round trip failed for " + format);
            }
        }
        System.out.printf("PASS Java %s headless, UTC, CA trust store, DejaVu Sans, PNG and JPEG%n",
                Runtime.version());
    }
}
