package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Renders already-produced clips in order; it never invokes a generation provider. */
@Component
public class StudioFfmpegRenderer {
    private static final int MAX_CLIPS = 10;
    private static final long MAX_OUTPUT = 20L * 1024 * 1024;
    private final String ffmpeg;
    private final Duration timeout;

    public StudioFfmpegRenderer(@Value("${studio.ffmpeg.command:ffmpeg}") String ffmpeg,
                                @Value("${studio.ffmpeg.timeout:PT2M}") Duration timeout) {
        if (ffmpeg.isBlank() || timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Invalid FFmpeg configuration");
        this.ffmpeg = ffmpeg;
        this.timeout = timeout;
    }

    public byte[] render(List<Clip> clips) {
        if (clips == null || clips.isEmpty() || clips.size() > MAX_CLIPS) throw new IllegalArgumentException("One to ten clips are required");
        Path root = null;
        try {
            root = Files.createTempDirectory("studio-video-");
            var segments = new ArrayList<Path>();
            for (int i = 0; i < clips.size(); i++) {
                var clip = clips.get(i);
                Path input = root.resolve("input-" + i + ".mp4");
                Path output = root.resolve("segment-" + i + ".mp4");
                Files.write(input, clip.bytes());
                String filter = "scale=1080:1920:force_original_aspect_ratio=decrease,pad=1080:1920:(ow-iw)/2:(oh-ih)/2:black,setsar=1,fps=30";
                if (!clip.overlayText().isBlank()) {
                    Path text = root.resolve("overlay-" + i + ".txt");
                    Files.writeString(text, clip.overlayText(), StandardCharsets.UTF_8);
                    filter += ",drawtext=textfile='" + escapeFilterPath(text) + "':expansion=none:fontcolor=white:fontsize=52:borderw=3:bordercolor=black:x=(w-text_w)/2:y=h*0.82";
                }
                boolean audio=hasAudio(input,root.resolve("audio-"+i+".txt"));
                var command=new ArrayList<String>(List.of(ffmpeg,"-nostdin","-v","error","-protocol_whitelist","file,pipe","-i",input.toString()));
                if(!audio) command.addAll(List.of("-f","lavfi","-i","anullsrc=channel_layout=stereo:sample_rate=48000"));
                command.addAll(List.of("-map","0:v:0","-map",audio?"0:a:0":"1:a:0","-vf",filter,"-af","apad","-shortest","-c:v","libx264","-preset","veryfast","-pix_fmt","yuv420p","-c:a","aac","-ar","48000","-ac","2","-movflags","+faststart","-y",output.toString()));
                run(command);
                if (Files.size(output) > MAX_OUTPUT) throw new IllegalStateException("Rendered segment exceeds asset limit");
                segments.add(output);
            }
            Path concat = root.resolve("list.txt");
            var list = new StringBuilder();
            for (Path segment : segments) list.append("file '").append(segment.getFileName()).append("'\n");
            Files.writeString(concat, list, StandardCharsets.UTF_8);
            Path result = root.resolve("output.mp4");
            run(List.of(ffmpeg,"-nostdin","-v","error","-f","concat","-safe","1","-i",concat.toString(),"-c","copy","-movflags","+faststart","-y",result.toString()));
            long size = Files.size(result);
            if (size == 0 || size > MAX_OUTPUT) throw new IllegalStateException("Rendered output exceeds asset limit");
            return Files.readAllBytes(result);
        } catch (IOException e) {
            throw new IllegalStateException("Could not render video", e);
        } finally {
            if (root != null) deleteTree(root);
        }
    }

    private boolean hasAudio(Path input,Path probe) throws IOException {
        var process=new ProcessBuilder("ffprobe","-v","error","-protocol_whitelist","file,pipe","-select_streams","a:0","-show_entries","stream=index","-of","csv=p=0","-i",input.toString()).redirectOutput(probe.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if(!process.waitFor(15,TimeUnit.SECONDS)){process.destroyForcibly();throw new IllegalStateException("Audio probe timed out");}
            if(process.exitValue()!=0 || Files.size(probe)>128)throw new IllegalStateException("Could not inspect clip audio");
            return !Files.readString(probe).isBlank();
        } catch(InterruptedException e){process.destroyForcibly();Thread.currentThread().interrupt();throw new IllegalStateException("Audio probe interrupted",e);}
    }
    private void run(List<String> command) throws IOException {
        Process process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("FFmpeg timed out");
            }
            if (process.exitValue() != 0) throw new IllegalStateException("FFmpeg could not render the clips");
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("FFmpeg interrupted", e);
        }
    }
    private static String escapeFilterPath(Path path) {
        return path.toAbsolutePath().toString().replace("\\", "\\\\").replace(":", "\\:").replace("'", "\\'");
    }
    private static void deleteTree(Path root) {
        try (var files = Files.walk(root)) {
            files.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }
    public record Clip(byte[] bytes, String overlayText) {
        public Clip {
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_OUTPUT) throw new IllegalArgumentException("Invalid clip");
            if (overlayText == null || overlayText.length() > 1000 || overlayText.indexOf('\0') >= 0) throw new IllegalArgumentException("Invalid overlay");
            bytes = bytes.clone();
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }
}
