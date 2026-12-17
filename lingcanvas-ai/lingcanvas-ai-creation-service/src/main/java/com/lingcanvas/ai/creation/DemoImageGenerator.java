package com.lingcanvas.ai.creation;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import javax.imageio.ImageIO;
import org.springframework.stereotype.Component;

/** Local-only renderer used to exercise task accounting and private delivery without a provider credential. */
@Component
class DemoImageGenerator {
    byte[] render(long provider, String prompt) throws Exception {
        return render(provider==401 ? prompt : provider + ":" + prompt);
    }

    byte[] render(String prompt) throws Exception {
        byte[] seed = MessageDigest.getInstance("SHA-256").digest(prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Color first = new Color(seed[0] & 0xff, seed[1] & 0xff, seed[2] & 0xff);
        Color second = new Color(seed[3] & 0xff, seed[4] & 0xff, seed[5] & 0xff);
        BufferedImage image = new BufferedImage(768, 768, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setPaint(new GradientPaint(0, 0, first, 768, 768, second));
            g.fillRect(0, 0, 768, 768);
            g.setColor(new Color(255, 255, 255, 92));
            for (int i = 0; i < 7; i++) {
                int x = 75 + (seed[6 + i] & 0xff) * 2;
                int y = 75 + (seed[13 + i] & 0xff) * 2;
                int size = 70 + (seed[20 + i] & 0x7f);
                g.fillOval(Math.min(x, 650), Math.min(y, 650), size, size);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }
}
