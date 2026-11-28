package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StudioPngRendererTest {
    @Test void createsPortraitCanvasWithoutChangingSourceAsset() throws Exception {
        var source=new BufferedImage(24,24,BufferedImage.TYPE_INT_RGB);
        var graphics=source.createGraphics();try {graphics.setColor(Color.RED);graphics.fillRect(0,0,24,24);} finally {graphics.dispose();}
        var original=new ByteArrayOutputStream();ImageIO.write(source,"png",original);byte[] bytes=original.toByteArray();
        UUID id=UUID.randomUUID();var assets=mock(StudioAssetStore.class);
        when(assets.read(id)).thenReturn(new StudioAssetStore.Asset(id,"image/png",bytes));
        var renderer=new StudioPngRenderer(assets,"ffmpeg");
        var overlay=new ObjectMapper().createObjectNode().put("title","Saturday");
        var rendered=ImageIO.read(new ByteArrayInputStream(renderer.render(id,overlay)));
        assertEquals(1080,rendered.getWidth());assertEquals(1920,rendered.getHeight());
        assertEquals(Color.RED.getRGB(),rendered.getRGB(540,960));
        assertArrayEquals(original.toByteArray(),bytes);
        verify(assets,times(1)).read(id);
    }
}
