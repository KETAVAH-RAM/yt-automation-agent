package com.ytagent.media;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Renders a YouTube thumbnail: a video frame, dark gradient and big outlined headline. */
public final class Thumbnail {
    private Thumbnail() {}

    public static void render(Path frame, String headline, Path out, boolean vertical) {
        System.setProperty("java.awt.headless", "true");
        int w = vertical ? 720 : 1280, h = vertical ? 1280 : 720;
        try {
            BufferedImage src = frame == null ? null : ImageIO.read(frame.toFile());
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (src != null) {
                double scale = Math.max((double) w / src.getWidth(), (double) h / src.getHeight());
                int sw = (int) (src.getWidth() * scale), sh = (int) (src.getHeight() * scale);
                g.drawImage(src, (w - sw) / 2, (h - sh) / 2, sw, sh, null);
            } else {
                g.setPaint(new GradientPaint(0, 0, new Color(0x1a1a2e), w, h, new Color(0xe94560)));
                g.fillRect(0, 0, w, h);
            }
            g.setPaint(new GradientPaint(0, h * 0.35f, new Color(0, 0, 0, 0), 0, h, new Color(0, 0, 0, 210)));
            g.fillRect(0, 0, w, h);

            String text = headline == null ? "" : headline.toUpperCase(Locale.ROOT).strip();
            if (text.isEmpty()) {
                // Nothing to write: save the plain framed image instead of failing the whole video.
                g.dispose();
                writeJpeg(img, out);
                return;
            }
            int size = vertical ? 96 : 110;
            List<String> lines;
            Font font;
            String family = new Font("Arial", Font.BOLD, 12).canDisplayUpTo(text) == -1 ? "Arial" : "Nirmala UI";
            do {
                font = new Font(family, Font.BOLD, size);
                lines = wrap(text, font, g, w - 80);
                size -= 6;
            } while ((lines.size() > 3 || lines.size() * size * 1.1 > h * 0.55) && size > 40);

            FontRenderContext frc = g.getFontRenderContext();
            float lineH = font.getSize() * 1.08f;
            float y = h - 50 - lineH * (lines.size() - 1);
            for (int i = 0; i < lines.size(); i++) {
                TextLayout tl = new TextLayout(lines.get(i), font, frc);
                float x = (float) (w - tl.getBounds().getWidth()) / 2f;
                Shape shape = tl.getOutline(AffineTransform.getTranslateInstance(x, y + i * lineH));
                g.setStroke(new BasicStroke(font.getSize() / 7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.setColor(Color.BLACK);
                g.draw(shape);
                g.setColor(i == 0 ? new Color(0xFFE500) : Color.WHITE);
                g.fill(shape);
            }
            g.dispose();
            writeJpeg(img, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> wrap(String text, Font font, Graphics2D g, int maxWidth) {
        List<String> lines = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String word : text.split("\\s+")) {
            String trial = cur.length() == 0 ? word : cur + " " + word;
            if (g.getFontMetrics(font).stringWidth(trial) > maxWidth && cur.length() > 0) {
                lines.add(cur.toString());
                cur = new StringBuilder(word);
            } else {
                cur = new StringBuilder(trial);
            }
        }
        if (cur.length() > 0) lines.add(cur.toString());
        return lines;
    }

    private static void writeJpeg(BufferedImage img, Path out) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        ImageWriteParam p = writer.getDefaultWriteParam();
        p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        p.setCompressionQuality(0.9f);
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out.toFile())) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(img, null, null), p);
        } finally {
            writer.dispose();
        }
    }
}
