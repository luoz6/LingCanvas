package com.lingcanvas.ai.creation;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Dual-mode studio image generator:
 * 1) When Banana 3 cloud API is enabled (AI_BANANA_ENABLED=true + key), calls live Banana 3 generation.
 * 2) In local zero-cost studio mode, semantically matches prompts and template styles against the curated
 *    112-artwork studio pack with deterministic artistic grading so distinct prompts & styles yield distinct images.
 * 3) Falls back to clean procedural rendering when no asset pack directory is present (e.g. isolated unit tests).
 */
@Component
class DemoImageGenerator {
    private static final Logger LOG = LoggerFactory.getLogger(DemoImageGenerator.class);
    private final BananaImageClient banana;
    private final Path assetsDir;

    private record Rule(String file, String[] keywords, int weight) {}

    private static final List<Rule> STYLE_AND_SUBJECT_RULES = List.of(
            // Template style rules (64 curated style artworks in samples/styles-jpg/)
            new Rule("samples/styles-jpg/porcelain.jpg", new String[]{"青花瓷", "青花", "白瓷", "钴蓝", "porcelain"}, 12),
            new Rule("samples/styles-jpg/dunhuang.jpg", new String[]{"敦煌", "壁画", "飞天", "赭石", "dunhuang"}, 12),
            new Rule("samples/styles-jpg/wash.jpg", new String[]{"水墨", "写意", "墨色", "江南", "丹顶鹤", "wash"}, 11),
            new Rule("samples/styles-jpg/gongbi.jpg", new String[]{"工笔", "重彩", "绢本", "锦鲤", "荷塘", "gongbi"}, 12),
            new Rule("samples/styles-jpg/mineral.jpg", new String[]{"青绿", "山水", "石青", "石绿", "金线", "mineral"}, 12),
            new Rule("samples/styles-jpg/immortal.jpg", new String[]{"仙境", "奇峰", "悬浮山", "霞光", "白鹿", "immortal"}, 12),
            new Rule("samples/styles-jpg/papercut.jpg", new String[]{"剪纸", "剪影", "朱红", "镂空", "papercut"}, 12),
            new Rule("samples/styles-jpg/lacquer.jpg", new String[]{"漆艺", "黑金", "描金", "金箔", "lacquer"}, 12),

            new Rule("samples/styles-jpg/daylight.jpg", new String[]{"自然侧光", "窗边自然侧光", "白瓷杯", "daylight"}, 10),
            new Rule("samples/styles-jpg/minimal.jpg", new String[]{"纯色极简", "极简布景", "minimal"}, 10),
            new Rule("samples/styles-jpg/warm.jpg", new String[]{"暖调木桌", "胡桃木", "warm"}, 10),
            new Rule("samples/styles-jpg/studio.jpg", new String[]{"柔光棚拍", "漫射柔光", "棚拍", "studio"}, 10),
            new Rule("samples/styles-jpg/editorial.jpg", new String[]{"杂志构图", "留白", "editorial"}, 10),
            new Rule("samples/styles-jpg/contrast.jpg", new String[]{"明暗对比", "方向光", "contrast"}, 10),
            new Rule("samples/styles-jpg/splash.jpg", new String[]{"水花", "水珠", "柠檬汽水", "高速摄影", "splash"}, 12),
            new Rule("samples/styles-jpg/outdoors.jpg", new String[]{"户外森系", "苔藓", "岩石", "叶影", "outdoors"}, 11),

            new Rule("samples/styles-jpg/watercolor.jpg", new String[]{"水彩", "晕染", "透明水彩", "watercolor"}, 12),
            new Rule("samples/styles-jpg/ink.jpg", new String[]{"墨线", "速写", "钢笔", "ink"}, 11),
            new Rule("samples/styles-jpg/gouache.jpg", new String[]{"水粉", "哑光颗粒", "gouache"}, 12),
            new Rule("samples/styles-jpg/collage.jpg", new String[]{"剪纸拼贴", "拼贴", "collage"}, 11),
            new Rule("samples/styles-jpg/pastel.jpg", new String[]{"粉彩", "雾面粉彩", "pastel"}, 11),
            new Rule("samples/styles-jpg/poster.jpg", new String[]{"复古海报", "平面海报", "poster"}, 11),
            new Rule("samples/styles-jpg/impasto.jpg", new String[]{"厚涂", "油画", "刀痕", "笔触", "impasto"}, 11),
            new Rule("samples/styles-jpg/pixel.jpg", new String[]{"像素", "方格", "复古游戏", "pixel"}, 12),

            new Rule("samples/styles-jpg/breeze.jpg", new String[]{"晴日清新", "海边栈道", "短发", "breeze"}, 11),
            new Rule("samples/styles-jpg/film.jpg", new String[]{"复古胶片", "胶片颗粒", "film"}, 11),
            new Rule("samples/styles-jpg/cinema.jpg", new String[]{"电影光影", "青橙对比", "电影剧照", "cinema"}, 11),
            new Rule("samples/styles-jpg/mono.jpg", new String[]{"黑白肖像", "黑白", "单色", "mono"}, 11),
            new Rule("samples/styles-jpg/fashion.jpg", new String[]{"时尚大片", "杂志布光", "fashion"}, 11),
            new Rule("samples/styles-jpg/backlight.jpg", new String[]{"朦胧逆光", "逆光", "发丝", "backlight"}, 11),
            new Rule("samples/styles-jpg/neon.jpg", new String[]{"紫蓝霓虹", "霓虹", "夜色", "neon"}, 10),
            new Rule("samples/styles-jpg/classic.jpg", new String[]{"古典油绘", "古典肖像", "classic"}, 11),

            new Rule("samples/styles-jpg/sunny.jpg", new String[]{"晴空治愈", "草坡", "白云", "sunny"}, 11),
            new Rule("samples/styles-jpg/galaxy.jpg", new String[]{"梦幻星河", "银河", "星空", "星光", "galaxy"}, 11),
            new Rule("samples/styles-jpg/cyber.jpg", new String[]{"赛博", "赛博都市", "未来城市", "cyber"}, 12),
            new Rule("samples/styles-jpg/snow.jpg", new String[]{"雪山晴光", "雪山", "雪峰", "snow"}, 11),
            new Rule("samples/styles-jpg/ruins.jpg", new String[]{"遗迹", "废墟", "藤蔓", "ruins"}, 12),
            new Rule("samples/styles-jpg/dusk.jpg", new String[]{"落日熔金", "夕阳", "晚霞", "斜阳", "dusk"}, 11),
            new Rule("samples/styles-jpg/aurora.jpg", new String[]{"极光", "天幕", "aurora"}, 12),
            new Rule("samples/styles-jpg/mist.jpg", new String[]{"青山晨雾", "晨雾", "薄雾", "山谷", "mist"}, 11),

            new Rule("samples/styles-jpg/nordic.jpg", new String[]{"北欧原木", "北欧", "橡木", "客厅", "书房", "nordic"}, 11),
            new Rule("samples/styles-jpg/luxury.jpg", new String[]{"现代轻奢", "大理石", "轻奢", "luxury"}, 11),
            new Rule("samples/styles-jpg/cream.jpg", new String[]{"奶油柔居", "奶油", "卧室", "cream"}, 11),
            new Rule("samples/styles-jpg/wabi.jpg", new String[]{"侘寂", "微水泥", "朴素", "wabi"}, 12),
            new Rule("samples/styles-jpg/oriental.jpg", new String[]{"新中式", "木格栅", "胡桃木", "oriental"}, 11),
            new Rule("samples/styles-jpg/loft.jpg", new String[]{"工业阁楼", "裸露砖墙", "黑钢", "loft"}, 11),
            new Rule("samples/styles-jpg/midcentury.jpg", new String[]{"中古复兴", "中古", "几何家具", "midcentury"}, 12),
            new Rule("samples/styles-jpg/coastal.jpg", new String[]{"海岸度假", "拱门", "海边", "coastal"}, 11),

            new Rule("samples/styles-jpg/chibi.jpg", new String[]{"Q版", "萌宠", "大眼睛", "chibi"}, 11),
            new Rule("samples/styles-jpg/detective.jpg", new String[]{"侦探", "猎鹿帽", "斗篷", "detective"}, 12),
            new Rule("samples/styles-jpg/plush.jpg", new String[]{"毛绒", "玩偶", "缝线", "plush"}, 11),
            new Rule("samples/styles-jpg/clay.jpg", new String[]{"黏土", "粘土", "微缩", "手作", "clay"}, 12),
            new Rule("samples/styles-jpg/storybook.jpg", new String[]{"童话绘本", "绘本", "童书", "storybook"}, 11),
            new Rule("samples/styles-jpg/petstudio.jpg", new String[]{"萌宠写真", "柯基", "柴犬", "垂耳兔", "橘猫", "petstudio"}, 11),
            new Rule("samples/styles-jpg/pop.jpg", new String[]{"波普", "漫画", "网点", "pop"}, 11),
            new Rule("samples/styles-jpg/lowpoly.jpg", new String[]{"低多边形", "多边形", "lowpoly"}, 12),

            new Rule("samples/styles-jpg/scifi.jpg", new String[]{"科幻电影", "行星", "星际", "科幻", "scifi"}, 12),
            new Rule("samples/styles-jpg/gloss.jpg", new String[]{"立体广告", "三维渲染", "高光材质", "gloss"}, 11),
            new Rule("samples/styles-jpg/screenprint.jpg", new String[]{"复古丝印", "丝印", "半调", "screenprint"}, 12),
            new Rule("samples/styles-jpg/montage.jpg", new String[]{"潮流拼贴", "撕纸", "实验拼贴", "montage"}, 11),
            new Rule("samples/styles-jpg/geometric.jpg", new String[]{"极简几何", "几何图形", "geometric"}, 11),
            new Rule("samples/styles-jpg/synth.jpg", new String[]{"合成浪潮", "蒸汽波", "复古未来", "synth"}, 12),
            new Rule("samples/styles-jpg/woodcut.jpg", new String[]{"木刻", "刀痕", "版画", "woodcut"}, 12),
            new Rule("samples/styles-jpg/holo.jpg", new String[]{"镭射", "幻彩", "珠光", "holo"}, 12),

            // Inspiration gallery subjects (48 curated artworks in inspiration/)
            new Rule("inspiration/audio.jpg", new String[]{"耳机", "头戴耳机", "音频", "明黄"}, 10),
            new Rule("inspiration/amber.jpg", new String[]{"香水", "滴管瓶", "琥珀", "棕榈叶", "玻璃瓶"}, 10),
            new Rule("inspiration/time.jpg", new String[]{"腕表", "手表", "表盘"}, 10),
            new Rule("inspiration/sneaker.jpg", new String[]{"运动鞋", "球鞋", "鞋"}, 10),
            new Rule("inspiration/instant.jpg", new String[]{"拍立得", "复古相机", "相机"}, 10),
            new Rule("inspiration/sage.jpg", new String[]{"随行瓶", "保温杯", "水杯", "哑光绿"}, 10),
            new Rule("inspiration/lens.jpg", new String[]{"镜头", "单反", "暗房", "摄影器材"}, 10),
            new Rule("inspiration/latte.jpg", new String[]{"咖啡", "拉花", "拿铁", "咖啡馆"}, 10),
            new Rule("inspiration/fox.jpg", new String[]{"狐狸", "雪地", "毛发"}, 10),
            new Rule("inspiration/tabby.jpg", new String[]{"虎斑猫", "猫", "小猫", "猫咪", "沙发"}, 9),
            new Rule("inspiration/bird.jpg", new String[]{"翠鸟", "小鸟", "鸟", "羽毛"}, 10),
            new Rule("inspiration/acorn.jpg", new String[]{"松鼠", "绒毛"}, 10),
            new Rule("inspiration/elephant.jpg", new String[]{"大象", "丛林"}, 10),
            new Rule("inspiration/lion.jpg", new String[]{"狮子", "雄狮", "草原"}, 10),
            new Rule("inspiration/kyoto.jpg", new String[]{"京都", "石板", "古都", "木屋", "塔楼"}, 10),
            new Rule("inspiration/facets.jpg", new String[]{"白色建筑", "现代建筑", "玻璃立面"}, 9),
            new Rule("inspiration/neon.jpg", new String[]{"夜晚街道", "城市街道", "湿润路面", "雨夜"}, 10),
            new Rule("inspiration/city.jpg", new String[]{"摩天楼", "高楼", "黑白建筑"}, 9),
            new Rule("inspiration/refuge.jpg", new String[]{"雾中木屋", "湖边木屋", "高山木屋", "小屋"}, 9),
            new Rule("inspiration/westminster.jpg", new String[]{"钟楼", "英伦", "河岸"}, 10),
            new Rule("inspiration/starlight.jpg", new String[]{"流星", "雪山夜色", "长曝光"}, 9),
            new Rule("inspiration/boat.jpg", new String[]{"翡翠湖", "木栈桥", "小船", "湖泊", "帆船"}, 9),
            new Rule("inspiration/bouquet.jpg", new String[]{"花束", "静物", "古典油画", "花瓣"}, 9),
            new Rule("inspiration/pigment.jpg", new String[]{"颜料", "水中扩散", "流体", "抽象"}, 9),
            new Rule("inspiration/sparks.jpg", new String[]{"烟花", "焰火", "节日"}, 10),
            new Rule("inspiration/liquid.jpg", new String[]{"液态金属", "金属", "熔化"}, 10),
            new Rule("inspiration/portal.jpg", new String[]{"传送门", "通道", "光门"}, 10),
            new Rule("inspiration/canyon.jpg", new String[]{"峡谷", "公路", "赤岩", "荒漠"}, 10),
            new Rule("inspiration/midnight.jpg", new String[]{"星海", "孤舟", "镜面湖"}, 9),
            new Rule("inspiration/mirror.jpg", new String[]{"蓝调湖面", "雪山倒影", "对称"}, 9),
            new Rule("inspiration/avenue.jpg", new String[]{"金色长街", "天际线", "大道"}, 9)
    );

    DemoImageGenerator() {
        this(null, "");
    }

    @Autowired
    DemoImageGenerator(BananaImageClient banana, @Value("${AI_STUDIO_ASSETS_DIR:/studio-assets}") String assetsDir) {
        this.banana = banana;
        this.assetsDir = (assetsDir == null || assetsDir.isBlank()) ? null : Path.of(assetsDir);
    }

    byte[] render(long provider, String prompt) throws Exception {
        if (banana != null && banana.isEnabled()) {
            try {
                return banana.generatePng(prompt);
            } catch (Exception failure) {
                LOG.warn("Banana 3 cloud call failed ({}), falling back to local studio renderer",
                        failure.getClass().getSimpleName());
            }
        }
        return render(provider == 401 ? prompt : provider + ":" + prompt);
    }

    byte[] render(String prompt) throws Exception {
        String safePrompt = prompt == null ? "" : prompt;
        byte[] seed = MessageDigest.getInstance("SHA-256").digest(safePrompt.getBytes(StandardCharsets.UTF_8));
        Path matched = matchStudioAsset(safePrompt, seed);
        if (matched != null) {
            try {
                return renderCuratedArt(matched, safePrompt, seed);
            } catch (Exception unreadable) {
                LOG.debug("Studio asset fallback for {}: {}", matched.getFileName(), unreadable.getMessage());
            }
        }
        return renderProceduralFallback(seed);
    }

    private Path matchStudioAsset(String prompt, byte[] seed) {
        if (assetsDir == null || !Files.isDirectory(assetsDir)) return null;
        String lower = prompt.toLowerCase(Locale.ROOT);
        int bestScore = 0;
        List<Path> bestCandidates = new ArrayList<>();
        Map<String, Path> existingPool = new LinkedHashMap<>();

        for (Rule rule : STYLE_AND_SUBJECT_RULES) {
            Path p = assetsDir.resolve(rule.file());
            if (!Files.isRegularFile(p)) continue;
            existingPool.put(rule.file(), p);
            int score = 0;
            for (String kw : rule.keywords()) {
                if (lower.contains(kw.toLowerCase(Locale.ROOT))) {
                    score += rule.weight();
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestCandidates.clear();
                bestCandidates.add(p);
            } else if (score > 0 && score == bestScore) {
                bestCandidates.add(p);
            }
        }

        int hashIdx = ((seed[0] & 0xff) << 8) | (seed[1] & 0xff);
        if (!bestCandidates.isEmpty()) {
            return bestCandidates.get(Math.floorMod(hashIdx, bestCandidates.size()));
        }
        if (!existingPool.isEmpty()) {
            var all = new ArrayList<>(existingPool.values());
            return all.get(Math.floorMod(hashIdx, all.size()));
        }
        return null;
    }

    private byte[] renderCuratedArt(Path file, String prompt, byte[] seed) throws Exception {
        BufferedImage src = ImageIO.read(file.toFile());
        if (src == null) throw new IllegalStateException("Could not decode image " + file);
        int size = 768;
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            // Subtle deterministic zoom/crop variation (1.00..1.08) so identical theme with different prompts varies nicely
            double zoom = 1.0 + ((seed[2] & 0x0f) / 180.0);
            int sw = src.getWidth();
            int sh = src.getHeight();
            int minDim = (int) Math.max(1, Math.round(Math.min(sw, sh) / zoom));
            int maxOffsetX = Math.max(0, sw - minDim);
            int maxOffsetY = Math.max(0, sh - minDim);
            int sx = maxOffsetX == 0 ? 0 : (int) Math.round(maxOffsetX * (0.35 + ((seed[3] & 0xff) / 255.0) * 0.30));
            int sy = maxOffsetY == 0 ? 0 : (int) Math.round(maxOffsetY * (0.35 + ((seed[4] & 0xff) / 255.0) * 0.30));
            g.drawImage(src, 0, 0, size, size, sx, sy, sx + minDim, sy + minDim, null);

            // Subtle artistic tint / monochrome grading if prompt explicitly asks for B&W or warm/cool tint
            String lower = prompt.toLowerCase(Locale.ROOT);
            if (lower.contains("黑白") || lower.contains("mono") || lower.contains("木刻")) {
                BufferedImage gray = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < size; y++) {
                    for (int x = 0; x < size; x++) {
                        int rgb = out.getRGB(x, y);
                        int r = (rgb >> 16) & 0xff, gr = (rgb >> 8) & 0xff, b = rgb & 0xff;
                        int lum = Math.min(255, Math.max(0, (int) (0.299 * r + 0.587 * gr + 0.114 * b)));
                        gray.setRGB(x, y, (lum << 16) | (lum << 8) | lum);
                    }
                }
                out = gray;
            } else {
                // Very subtle atmospheric light wash based on prompt digest so different prompts stay uniquely graded
                Color wash = new Color(
                        180 + (seed[5] & 0x3f),
                        190 + (seed[6] & 0x3f),
                        205 + (seed[7] & 0x2f),
                        14);
                g.setPaint(new GradientPaint(0, 0, wash, size, size, new Color(18, 22, 36, 18)));
                g.fillRect(0, 0, size, size);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(out, "png", bytes);
        return bytes.toByteArray();
    }

    private byte[] renderProceduralFallback(byte[] seed) throws Exception {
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
