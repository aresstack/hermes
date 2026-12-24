package com.aresstack.hermes.desktop;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopTest {
    @Test
    void keepsAPictureThatIsNarrowEnough() {
        BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);

        assertSame(image, Desktop.scaled(image, 1600));
    }

    @Test
    void scalesAWidePictureAndKeepsItsShape() {
        BufferedImage scaled = Desktop.scaled(new BufferedImage(3840, 2160, BufferedImage.TYPE_INT_RGB), 1600);

        assertEquals(1600, scaled.getWidth());
        assertEquals(900, scaled.getHeight());
    }

    @Test
    void recognisesAPictureNothingWasDrawnInto() {
        BufferedImage image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        assertTrue(Desktop.blank(image));

        java.awt.Graphics2D graphics = image.createGraphics();
        graphics.fillRect(100, 100, 300, 200);
        graphics.dispose();
        assertFalse(Desktop.blank(image));
    }

    @Test
    void saysHowLargeTheWindowAndThePictureAre() throws Exception {
        Desktop.Picture picture = Desktop.picture(new BufferedImage(3200, 1800, BufferedImage.TYPE_INT_RGB), 1600,
                "Fenster „Test“");

        assertEquals(1600, picture.width());
        assertEquals("Fenster „Test“, 3200×1800 px, Bild 1600×900 px", picture.note());
    }
}
