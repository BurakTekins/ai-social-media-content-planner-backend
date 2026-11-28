package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.UUID;

/** Deterministic local image rendering; the original asset is never modified. */
@Component
public class StudioPngRenderer {
    private final StudioAssetStore assets; private final String ffmpeg;
    public StudioPngRenderer(StudioAssetStore assets,@org.springframework.beans.factory.annotation.Value("${studio.ffmpeg.command:ffmpeg}") String ffmpeg){this.assets=assets;this.ffmpeg=ffmpeg;}
    public byte[] render(UUID imageId,ObjectNode overlay) {
        try {
            var asset=assets.read(imageId); var source=decode(asset);
            if(source==null)throw new IllegalArgumentException("Image format cannot be rendered as PNG");
            int width=1080,height=1920;
            var result=new BufferedImage(width,height,BufferedImage.TYPE_INT_ARGB);var g=result.createGraphics();
            try {
                g.setColor(Color.BLACK);g.fillRect(0,0,width,height);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                double imageScale=Math.min((double)width/source.getWidth(),(double)height/source.getHeight());
                int imageWidth=Math.max(1,(int)Math.round(source.getWidth()*imageScale)),imageHeight=Math.max(1,(int)Math.round(source.getHeight()*imageScale));
                g.drawImage(source,(width-imageWidth)/2,(height-imageHeight)/2,imageWidth,imageHeight,null);g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int size=Math.max(14,Math.min(72,width/22));g.setFont(new Font(Font.SANS_SERIF,Font.BOLD,size));
                int x=Math.max(8,width/30), y=Math.max(size,height-size*4);var metrics=g.getFontMetrics();
                for(String field:new String[]{"title","dateText","timeText"}) {
                    String text=overlay.path(field).asText("");if(text.length()>1000)throw new IllegalArgumentException("Overlay text is too long");
                    for(String line:wrap(text,metrics,Math.max(1,width-2*x))) {
                        if(y+metrics.getHeight()>height)throw new IllegalArgumentException("Overlay does not fit the image");
                        g.setColor(Color.BLACK);g.drawString(line,x+2,y+2);g.setColor(Color.WHITE);g.drawString(line,x,y);y+=metrics.getHeight();
                    }
                }
                if(overlay.hasNonNull("logoAssetId")) {
                    var logo=decode(assets.read(UUID.fromString(overlay.get("logoAssetId").asText())));
                    if(logo==null)throw new IllegalArgumentException("Logo format cannot be rendered");
                    double scale=Math.min(1.0,Math.min((width*0.2)/logo.getWidth(),(height*0.2)/logo.getHeight()));
                    int w=Math.max(1,(int)(logo.getWidth()*scale)),h=Math.max(1,(int)(logo.getHeight()*scale));g.drawImage(logo,width-w-x,x,w,h,null);
                }
            } finally {g.dispose();}
            var out=new ByteArrayOutputStream();if(!ImageIO.write(result,"png",out) || out.size()>StudioAssetValidator.MAX_BYTES)throw new IllegalStateException("Rendered PNG exceeds asset limit");return out.toByteArray();
        } catch(java.io.IOException e){throw new IllegalStateException("Could not render PNG",e);}
    }
    private BufferedImage decode(StudioAssetStore.Asset asset) throws java.io.IOException {
        BufferedImage image=ImageIO.read(new ByteArrayInputStream(asset.content()));
        if(image!=null || !asset.mimeType().equals("image/webp"))return image;
        java.nio.file.Path dir=java.nio.file.Files.createTempDirectory("studio-webp-");
        try {
            var input=dir.resolve("input.webp");var output=dir.resolve("output.png");java.nio.file.Files.write(input,asset.content());
            var process=new ProcessBuilder(ffmpeg,"-nostdin","-v","error","-protocol_whitelist","file,pipe","-i",input.toString(),"-frames:v","1","-y",output.toString()).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            boolean finished;try {finished=process.waitFor(15,java.util.concurrent.TimeUnit.SECONDS);} catch(InterruptedException e){process.destroyForcibly();Thread.currentThread().interrupt();throw new IllegalStateException("Image conversion interrupted",e);}
            if(!finished){process.destroyForcibly();throw new IllegalStateException("Image conversion timed out");}
            if(process.exitValue()!=0 || java.nio.file.Files.size(output)>StudioAssetValidator.MAX_BYTES)throw new IllegalStateException("Image conversion failed");
            return ImageIO.read(output.toFile());
        } finally {try(var files=java.nio.file.Files.walk(dir)){files.sorted(java.util.Comparator.reverseOrder()).forEach(path->{try{java.nio.file.Files.deleteIfExists(path);}catch(java.io.IOException ignored){}});}}
    }
    private java.util.List<String> wrap(String text,FontMetrics metrics,int width) {
        if(text.isBlank())return java.util.List.of();var lines=new java.util.ArrayList<String>();String line="";
        for(String word:text.trim().split("\\s+")) {String candidate=line.isEmpty()?word:line+" "+word;if(metrics.stringWidth(candidate)>width) {if(line.isEmpty())throw new IllegalArgumentException("Overlay word does not fit");lines.add(line);line=word;if(metrics.stringWidth(line)>width)throw new IllegalArgumentException("Overlay word does not fit");} else line=candidate;}
        if(!line.isEmpty())lines.add(line);return lines;
    }
}
