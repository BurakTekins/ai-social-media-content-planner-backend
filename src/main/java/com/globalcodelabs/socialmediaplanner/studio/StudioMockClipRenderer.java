package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

/** Creates a local still-frame fixture; it never contacts a paid provider. */
@Component
public class StudioMockClipRenderer {
    private final String ffmpeg;
    private final Duration timeout;
    public StudioMockClipRenderer(@Value("${studio.ffmpeg.command:ffmpeg}") String ffmpeg,@Value("${studio.ffmpeg.timeout:PT2M}") Duration timeout) {
        this.ffmpeg=ffmpeg;this.timeout=timeout;
    }
    public byte[] render(byte[] image,int seconds) {
        if(image==null || image.length==0 || image.length>StudioAssetValidator.MAX_BYTES || seconds<1 || seconds>60) throw new IllegalArgumentException("Invalid fixture frame");
        Path dir=null;
        try {
            dir=Files.createTempDirectory("studio-mock-clip-"); Path input=dir.resolve("frame"),output=dir.resolve("clip.mp4"); Files.write(input,image);
            var process=new ProcessBuilder(ffmpeg,"-nostdin","-v","error","-protocol_whitelist","file,pipe","-loop","1","-i",input.toString(),"-t",Integer.toString(seconds),"-vf","scale=360:640:force_original_aspect_ratio=decrease,pad=360:640:(ow-iw)/2:(oh-ih)/2:black,setsar=1,fps=15","-c:v","libx264","-preset","ultrafast","-pix_fmt","yuv420p","-movflags","+faststart","-an","-y",output.toString()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            boolean finished;
            try {finished=process.waitFor(timeout.toMillis(),TimeUnit.MILLISECONDS);} catch(InterruptedException e){process.destroyForcibly();Thread.currentThread().interrupt();throw new IllegalStateException("Fixture interrupted",e);}
            if(!finished){process.destroyForcibly();throw new IllegalStateException("Fixture timed out");}
            if(process.exitValue()!=0 || Files.size(output)==0 || Files.size(output)>StudioAssetValidator.MAX_BYTES) throw new IllegalStateException("Could not create fixture video");
            return Files.readAllBytes(output);
        } catch(java.io.IOException e){throw new IllegalStateException("Could not create fixture video",e);}
        finally {if(dir!=null) try(var files=Files.walk(dir)){files.sorted(Comparator.reverseOrder()).forEach(path->{try{Files.deleteIfExists(path);}catch(java.io.IOException ignored){}});}catch(java.io.IOException ignored){}}
    }
}
