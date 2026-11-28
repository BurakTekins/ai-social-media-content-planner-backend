package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class StudioFfmpegRendererTest {
    @TempDir Path temp;

    @Test void producesPortraitMp4InSceneOrderWithOverlay() throws Exception {
        Path red=clip("red", "red.mp4");
        Path blue=clip("blue", "blue.mp4");
        var renderer=new StudioFfmpegRenderer("ffmpeg", Duration.ofMinutes(2));
        byte[] bytes=renderer.render(List.of(new StudioFfmpegRenderer.Clip(Files.readAllBytes(red),"First"),
                new StudioFfmpegRenderer.Clip(Files.readAllBytes(blue),"Second")));
        Path output=temp.resolve("result.mp4");Files.write(output,bytes);
        Path metadata=temp.resolve("probe.json");
        run(List.of("ffprobe","-v","error","-select_streams","v:0","-show_entries","stream=width,height:format=duration","-of","json",output.toString()),metadata);
        var probe=new ObjectMapper().readTree(Files.readString(metadata));
        assertEquals(1080,probe.path("streams").get(0).path("width").asInt());
        assertEquals(1920,probe.path("streams").get(0).path("height").asInt());
        assertTrue(probe.path("format").path("duration").asDouble()>1.8);
        var first=frame(output,"0.5","first.png");var second=frame(output,"1.5","second.png");
        int firstRgb=first.getRGB(540,960),secondRgb=second.getRGB(540,960);
        assertTrue(((firstRgb>>16)&255)>(firstRgb&255));
        assertTrue((secondRgb&255)>((secondRgb>>16)&255));
        boolean lightPixel=false;
        for(int y=1500;y<1700 && !lightPixel;y+=2) for(int x=350;x<730;x+=2) {
            int rgb=first.getRGB(x,y);if(((rgb>>16)&255)>220 && ((rgb>>8)&255)>220 && (rgb&255)>220){lightPixel=true;break;}
        }
        assertTrue(lightPixel,"Expected white overlay text in first scene");
    }
    private Path clip(String color,String name) throws Exception {
        Path file=temp.resolve(name);
        run(List.of("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c="+color+":s=96x160:r=30","-t","1","-c:v","libx264","-pix_fmt","yuv420p","-y",file.toString()),null);
        return file;
    }
    private java.awt.image.BufferedImage frame(Path input,String at,String name) throws Exception {
        Path out=temp.resolve(name);
        run(List.of("ffmpeg","-nostdin","-v","error","-ss",at,"-i",input.toString(),"-frames:v","1","-y",out.toString()),null);
        return ImageIO.read(out.toFile());
    }
    private static void run(List<String> command,Path output) throws Exception {
        var builder=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.redirectOutput(output==null?ProcessBuilder.Redirect.DISCARD:ProcessBuilder.Redirect.to(output.toFile()));
        Process p=builder.start();assertTrue(p.waitFor(120,TimeUnit.SECONDS));assertEquals(0,p.exitValue());
    }
}
