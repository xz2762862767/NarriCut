package com.antigem.filmtalk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 纯本地解说文案引擎（不调用大模型、不联网）。
 * 依据 VideoAnalyzer 给出的画面/声音特征（人脸、明暗、色彩、节奏、响度、场景切换、高能点），
 * 按影视解说的叙事结构（钩子 → 推进 → 高能 → 收尾）选择与画面匹配的句式；
 * 支持用户填写「本段看点 / 剧情提示」，把人物、剧情和看点精准写进解说词；
 * 并结合校准后的配音语速自动控制段数与字数，让成片时长与目标时长对齐。
 */
public final class ScriptEngine {
    private ScriptEngine() {}

    public static final String STYLE_SUSPENSE = "suspense";
    public static final String STYLE_FUNNY = "funny";
    public static final String STYLE_HYPE = "hype";
    public static final String STYLE_WARM = "warm";
    public static final String STYLE_SCIENCE = "science";
    public static final String STYLE_SWEET = "sweet";
    public static final String STYLE_LIST = "hotlist";
    public static final String STYLE_STORY = "story";

    /** 用来校准当前音色 / 语速的示范句（约 18 字，与解说句长度接近）。 */
    public static final String CALIB_TEXT = "注意看，接下来这一段，信息量直接拉满。";

    /** 每段理想字数（模板句子 + 补充短句后的平均值）。 */
    private static final float IDEAL_CHARS_PER_SEG = 24.5f;
    private static final int MAX_SEGMENTS = 48;

    public static String styleName(String key) {
        if (STYLE_STORY.equals(key)) return "剧情解说";
        if (STYLE_SWEET.equals(key)) return "甜宠嗑糖";
        if (STYLE_LIST.equals(key)) return "名场面盘点";
        if (STYLE_FUNNY.equals(key)) return "搞笑吐槽";
        if (STYLE_HYPE.equals(key)) return "热血燃向";
        if (STYLE_WARM.equals(key)) return "走心温情";
        if (STYLE_SCIENCE.equals(key)) return "镜头拉片";
        return "爆款悬疑";
    }

    public static String styleMood(String key) {
        if (STYLE_STORY.equals(key)) return "故事解说";
        if (STYLE_SWEET.equals(key)) return "高甜心动";
        if (STYLE_LIST.equals(key)) return "高能盘点";
        if (STYLE_FUNNY.equals(key)) return "轻松搞笑";
        if (STYLE_HYPE.equals(key)) return "热血激昂";
        if (STYLE_WARM.equals(key)) return "温暖治愈";
        if (STYLE_SCIENCE.equals(key)) return "理性拆解";
        return "悬疑紧张";
    }

    // ------------------------------------------------------------------ 时长 / 段数规划（结合实测语速）

    private static float clampRate(float cps) {
        if (cps < 3f) return 5.0f;
        if (cps > 9f) return 9.0f;
        return cps;
    }

    private static int overheadMs(int n) {
        return overheadMs(n, 160);
    }

    private static int overheadMs(int n, int gapMs) {
        return 140 + Math.max(0, gapMs) * Math.max(0, n - 1) + 450;
    }

    private static float styleDensity(String styleKey) {
        return (STYLE_FUNNY.equals(styleKey) || STYLE_HYPE.equals(styleKey) || STYLE_LIST.equals(styleKey)) ? 1.12f : 1.0f;
    }

    private static StyleDef cloneStyle(StyleDef src) {
        StyleDef d = new StyleDef();
        d.hook = src.hook; d.closing = src.closing; d.tails = src.tails;
        d.hintHook = src.hintHook; d.hintBody = src.hintBody; d.hintBodyHi = src.hintBodyHi;
        d.titles = src.titles.clone();
        d.pools.putAll(src.pools);
        return d;
    }

    public static int segmentCount(int targetSeconds) {
        return segmentCount(targetSeconds, STYLE_SUSPENSE, 5.0f);
    }

    public static int segmentCount(int targetSeconds, String styleKey) {
        return segmentCount(targetSeconds, styleKey, 5.0f);
    }

    /**
     * 根据目标时长与「实测配音语速（字/秒，含标点）」计算需要多少段，保证解说不至于太短或太长。
     */
    public static int segmentCount(int targetSeconds, String styleKey, float charsPerSec) {
        return segmentCount(targetSeconds, styleKey, charsPerSec, 160);
    }

    /** gapMs：段间留白时长；交叉式解说会传 2200ms，让原声/音乐有呼吸空间。 */
    public static int segmentCount(int targetSeconds, String styleKey, float charsPerSec, int gapMs) {
        float rate = clampRate(charsPerSec);
        int sec = Math.max(3, targetSeconds);
        int n = Math.round(sec / 4.6f * styleDensity(styleKey));
        n = Math.max(2, Math.min(MAX_SEGMENTS, n));
        for (int it = 0; it < 4; it++) {
            int speechMs = Math.max(1000, sec * 1000 - overheadMs(n, gapMs));
            int chars = Math.round(speechMs / 1000f * rate);
            int n2 = Math.round(chars / IDEAL_CHARS_PER_SEG);
            n2 = Math.max(2, Math.min(MAX_SEGMENTS, n2));
            if (n2 == n) break;
            n = n2;
        }
        return n;
    }

    public static int targetChars(int targetSeconds) {
        return targetChars(targetSeconds, STYLE_SUSPENSE, 5.0f);
    }

    public static int targetChars(int targetSeconds, String styleKey) {
        return targetChars(targetSeconds, styleKey, 5.0f);
    }

    /** 解说词目标总字数（含标点）：扣除开头/段间/结尾停顿后，按实测语速估算。 */
    public static int targetChars(int targetSeconds, String styleKey, float charsPerSec) {
        return targetChars(targetSeconds, styleKey, charsPerSec, 160);
    }

    public static int targetChars(int targetSeconds, String styleKey, float charsPerSec, int gapMs) {
        int n = segmentCount(targetSeconds, styleKey, charsPerSec, gapMs);
        int sec = Math.max(3, targetSeconds);
        int speechMs = Math.max(1000, sec * 1000 - overheadMs(n, gapMs));
        return Math.max(12, Math.round(speechMs / 1000f * clampRate(charsPerSec)));
    }

    // ------------------------------------------------------------------ 风格句库

    private static final class StyleDef {
        String[] hook;
        String[] closing;
        String[] tails;
        String[] hintHook;
        String[] hintBody;
        String[] hintBodyHi;
        String[] titles = new String[6];
        final HashMap<String, String[]> pools = new HashMap<>();
        String[] generic() { return pools.get("generic"); }
    }

    private static final HashMap<String, StyleDef> STYLES = new HashMap<>();

    private static void reg(StyleDef d, String key, String... lines) {
        d.pools.put(key, lines);
    }

    static {
        // ------------------------------------------------------------ 爆款悬疑
        StyleDef s = new StyleDef();
        s.hook = new String[]{
                "注意看，接下来这一段，信息量直接拉满。",
                "千万别眨眼，真正的好戏，现在才开场。",
                "这一段，我劝你千万别开倍速。",
                "开局就不对劲，越往后看越让人后背发凉。"
        };
        s.closing = new String[]{
                "看到最后才明白，真正的后劲，才刚刚开始。",
                "故事停在这一秒，可悬念已经留在了心里。",
                "如果是你，这个结局你会怎么选？",
                "关注我，下一条继续带你看懂好片。"
        };
        s.tails = new String[]{"悬念一下就起来了。", "细节直接拉满。", "越看越不对劲。", "信息量有点大。",
                "千万别走神。", "好戏还在后头。", "气氛瞬间绷紧。", "这里全是伏笔。", "每一秒都有用。"};
        s.hintHook = new String[]{"先看这一段：", "先说背景：", "故事是这样的："};
        s.hintBody = new String[]{"剧情推进到这里：", "再看这一段：", "注意这个细节：", "接下来，"};
        s.hintBodyHi = new String[]{"高能来了！", "注意，转折来了："};
        s.titles = new String[]{"别眨眼，好戏才刚开始", "暗夜之下，悬念才刚刚开始", "两个人同框的那一刻，故事失控了",
                "镜头一切，故事彻底变了味", "注意看，高能反转就在这一秒", "这一段的后劲，比想象中更大"};
        reg(s, "cut", "紧接着镜头猛地一转，新场景直接砸到眼前。", "画面一切，节奏瞬间就变了。", "镜头突然切走，故事也翻开了新的一页。");
        reg(s, "highlight", "注意，高能来了！画面和配乐同时顶满！", "全片最炸裂的一下，就在这一秒！", "这一幕，直接把悬念推到了顶点！", "看到这里，心跳是不是也跟着加快了？");
        reg(s, "twoFaces", "两个人正面同框，空气里全是火药味。", "镜头把两个人框在一起，故事开始失控。", "谁都不肯退一步，对峙感直接拉满。");
        reg(s, "crowd", "镜头拉开，密密麻麻的人群铺满整个画面。", "人海一眼望不到头，场面大得有点吓人。", "画面里全是攒动的人影，压迫感扑面而来。");
        reg(s, "city", "高楼一排排压过来，整座城市都像藏着秘密。", "画面里全是钢筋森林，压迫感直接拉满。", "城市天际线一出来，故事格局一下就大了。");
        reg(s, "citycrowd", "高楼底下是人山人海，这阵仗一看就不简单。", "整座城市和人群一起铺开，压迫感直接拉满。", "楼群越高、人海越密，画面里的悬念就越重。");
        reg(s, "nature", "镜头掠过成片草木，画面一下安静了下来。", "山野和绿意铺开，气氛反而更让人心里发紧。");
        reg(s, "snow", "白茫茫的雪地里，两个人的身影格外显眼。", "雪还在下，故事已经在这片白色里悄悄开场。", "雪地干净得像一张白纸，画面里的人却一点都不安静。");
        reg(s, "sweet", "两个人凑在一起，气氛轻松得不像话。", "一个眼神、一个动作，默契全写在画面里。", "没有剑拔弩张，画面里全是藏不住的亲近。");
        reg(s, "dark", "光线压得很低，气氛一下就沉了下来。", "暗调画面里，连呼吸都像被放轻了。");
        reg(s, "bright", "画面一下亮了起来，可气氛反而更不对劲。", "光线越通透，藏在背后的秘密就越刺眼。");
        reg(s, "closeup", "镜头给到特写，一个眼神就全是戏。", "所有的情绪，都写在了这张脸上。");
        reg(s, "oneFace", "主角再次入画，节奏也跟着稳了下来。", "画面里只有一个人，却怎么看都不简单。");
        reg(s, "noFace", "镜头没有急着交代人物，环境先把气氛拉满。", "画面先交给了环境，安静得让人心里发紧。");
        reg(s, "slow", "节奏慢了下来，安静得像在憋一个大招。", "镜头稳稳停住，空气仿佛都凝固了。");
        reg(s, "fast", "画面快速切换，每一次转场都在加速心跳。", "剪辑越来越快，根本不给人喘息的机会。");
        reg(s, "loud", "配乐突然顶了上来，情绪瞬间被推到顶点。", "音效一响，整个气氛立刻紧绷起来。");
        reg(s, "color", "色调浓烈又压抑，故事的张力一下就出来了。", "冷暖撞在一起，画面里全是说不出的情绪。");
        reg(s, "generic", "可就在下一秒，故事突然拐了个弯。", "你以为这就完了？更绝的还在后面。", "看似平静的画面，其实处处都是伏笔。",
                "细节一个接一个，根本不敢分神。", "镜头没有多说一句话，却什么都交代了。");
        STYLES.put(STYLE_SUSPENSE, s);

        // ------------------------------------------------------------ 热血燃向
        s = new StyleDef();
        s.hook = new String[]{
                "燃起来了！这一段，建议直接戴耳机看！",
                "高能预警！接下来的每一秒都别错过！",
                "节奏拉满，这一段一开场就不给人喘息！",
                "这一下太炸了，全程高能没有尿点！"
        };
        s.closing = new String[]{
                "这一段的燃点，值得你再看三遍！",
                "关注我，下一条继续高能输出！",
                "爽感拉满，看到最后的都赚到了！",
                "别急着划走，高光才刚刚开始！"
        };
        s.tails = new String[]{"爽感直接拉满！", "节奏直接顶到最满！", "燃点瞬间被彻底引爆！", "根本不给人喘息！",
                "气势直接拉满！", "高能持续输出！", "看得人热血上头！", "这一下真的太炸了！", "帅到没朋友！"};
        s.hintHook = new String[]{"先一句话说清看点：", "高能预警！", "先把气氛烘到这儿："};
        s.hintBody = new String[]{"紧接着，", "再看这一波：", "节奏拉满：", "重点来了："};
        s.hintBodyHi = new String[]{"高能爆发！", "太顶了！"};
        s.titles = new String[]{"节奏拉满，看到最后太燃了", "暗场蓄力，下一秒彻底爆发", "正面硬刚，气势直接拉满",
                "全程高能，根本停不下来", "高能预警！这一段直接封神", "这一段，建议戴耳机再看一遍"};
        reg(s, "cut", "镜头猛地一切，新的战场直接打开！", "画面一转，节奏立刻提速！", "下一幕一出来，气势直接换了！");
        reg(s, "highlight", "就是现在，全片最燃的一幕炸开了！", "这一下太顶了，情绪直接冲上巅峰！", "注意看，高光时刻正式到来！", "全场最强的一击，直接封神！");
        reg(s, "twoFaces", "两个人正面硬刚，气势谁也不让谁！", "同框就是对决，压迫感直接拉满！", "眼神一对上，火药味瞬间就炸了！");
        reg(s, "crowd", "看看这人山人海的阵仗，场面直接拉满！", "人潮一眼望不到边，这排面太顶了！", "这么多人同框，气势直接冲出屏幕！");
        reg(s, "city", "高楼林立，气势直接铺满整个屏幕！", "这座城市的天际线，一出场就是大片感！", "楼群一路铺到天边，格局瞬间打开！");
        reg(s, "citycrowd", "高楼林立、人山人海，这画面气势直接封神！", "看看这人群和天际线，排面直接拉满！", "城市加人海，视觉冲击力直接顶满！");
        reg(s, "nature", "绿意铺满画面，呼吸感一下就出来了！", "镜头掠过山野，格局和气势同时拉满！");
        reg(s, "snow", "雪地里的快乐直接拉满，隔着屏幕都跟着笑！", "白雪配笑脸，这一段甜度直接爆表！", "冰天雪地也挡不住这波热闹，气氛直接起飞！");
        reg(s, "sweet", "两个人一同框，快乐和甜度一起拉满！", "这互动太有爱了，气氛直接甜到冒泡！", "一个敢闹一个愿陪，这默契直接拉满！");
        reg(s, "dark", "暗场压下来，像暴风雨前的最后一秒！", "光线越暗，藏着的爆发力就越强！");
        reg(s, "bright", "画面瞬间点亮，气势也跟着冲了起来！", "光线全开，这一下亮得让人热血上头！");
        reg(s, "closeup", "特写给到位，眼神里全是杀气！", "一个特写，气场直接压满屏幕！");
        reg(s, "oneFace", "主角稳稳站住，气场全开！", "一个人撑起全场，这状态太顶了！");
        reg(s, "noFace", "镜头先给环境蓄力，下一秒就要彻底爆发！", "还没看到人物，张力已经先拉满了！");
        reg(s, "slow", "节奏先收一下，这是在为爆发蓄力！", "安静只是假象，下一秒就要炸！");
        reg(s, "fast", "镜头连切，节奏快得让人心跳加速！", "画面高速推进，爽感一波接一波！");
        reg(s, "loud", "配乐一响，整个人瞬间就燃起来了！", "鼓点砸下来的那一刻，情绪直接起飞！");
        reg(s, "color", "色彩全开，画面冲击力直接拉满！", "光影撞在一起，热血感一下就出来了！");
        reg(s, "generic", "紧接着，局势再次升级！", "更猛的操作，还在后面！", "这节奏，根本停不下来！", "每一步都踩在爽点上！", "别眨眼，爆发就在下一秒！");
        STYLES.put(STYLE_HYPE, s);

        // ------------------------------------------------------------ 走心温情
        s = new StyleDef();
        s.hook = new String[]{
                "有些故事，不需要台词，一个镜头就够了。",
                "慢下来看，这一段藏着最戳人的温柔。",
                "如果这一刻能停住，你希望停在谁身边？",
                "别急着划走，这是一个会让人安静下来的片段。"
        };
        s.closing = new String[]{
                "有些画面不用解释，懂的人自然会懂。",
                "愿每一个认真生活的人，都被温柔以待。",
                "把这一刻留在心里，我们下一条再见。",
                "时间会带走很多，但有些瞬间一直都在。"
        };
        s.tails = new String[]{"温柔藏在细节里。", "情绪一下涌上来。", "时间像慢了下来。", "看一眼就记住了。",
                "心也跟着软了。", "这一刻值得留住。", "后劲真的很足。", "越品越有味道。", "安静又有力量。"};
        s.hintHook = new String[]{"这个故事讲的是：", "先把故事说给你听：", "这一段，说的是："};
        s.hintBody = new String[]{"慢慢看，", "故事走到这里：", "再看这一刻：", "镜头没有说出口的是："};
        s.hintBodyHi = new String[]{"最戳人的是：", "就在这一刻："};
        s.titles = new String[]{"慢下来，才看得见这份温柔", "夜色里，藏着说不出口的心事", "并肩的那一刻，什么都懂了",
                "镜头慢慢走，故事慢慢留", "这一幕，看懂的人都会沉默", "有些故事，一个眼神就够了"};
        reg(s, "cut", "镜头轻轻一转，故事换了一个呼吸。", "画面慢慢铺开，情绪也跟着沉了下来。", "下一幕出来，时间像被拉长了一点。");
        reg(s, "highlight", "最戳人的一刻来了，连呼吸都跟着轻了。", "就是这一秒，所有情绪一下涌了上来。", "这一幕不吵不闹，却最让人破防。", "原来最动人的话，都藏在这一眼里。");
        reg(s, "twoFaces", "两个人静静同框，很多话都不用说了。", "并肩站在一起，就是最让人安心的画面。", "那一刻，他们谁也没有先移开视线。");
        reg(s, "crowd", "人海之中，每个人都带着自己的故事。", "镜头扫过人群，热闹里藏着各自的悲欢。", "那么多人擦肩而过，总有一个身影让人停住目光。");
        reg(s, "city", "高楼之间，藏着无数普通人的烟火日常。", "城市很大，镜头却把目光留在了这一刻。", "万家灯火背后，都是认真生活的模样。");
        reg(s, "citycrowd", "城市很大，人海很挤，每个人都在奔赴自己的生活。", "高楼之下人来人往，热闹里全是烟火气。", "人海里的一眼，往往就是故事的开头。");
        reg(s, "nature", "风穿过草木，时间好像也跟着慢了下来。", "满眼绿意里，藏着最治愈的安静。");
        reg(s, "snow", "雪落了一地，两个人的笑闹把冬天都暖化了。", "白茫茫的雪地里，最简单的快乐最让人心动。", "雪色很冷，可画面里的笑声是热的。");
        reg(s, "sweet", "两个人在一起，连空气都变得甜甜的。", "不用一句台词，一个动作就藏着满满在乎。", "最好的陪伴，大概就是陪你把雪玩成童话。");
        reg(s, "dark", "夜色温柔地落下来，心事也藏进了暗处。", "光线暗下来，情绪反而更清楚了。");
        reg(s, "bright", "光线暖融融的，连时间都像慢了下来。", "画面亮起来的那一刻，心也跟着软了。");
        reg(s, "closeup", "镜头靠得很近，每一丝情绪都看得清。", "一个眼神停留，胜过千言万语。");
        reg(s, "oneFace", "一个人安静入画，故事就有了温度。", "镜头守在这里，像是在等一个答案。");
        reg(s, "noFace", "镜头先停在风景里，却全是说不出口的情绪。", "画面慢下来，安静反而装下了最多的心事。");
        reg(s, "slow", "镜头慢慢停住，把这一刻留给了我们。", "节奏缓下来，连风都像在轻轻叹气。");
        reg(s, "fast", "画面动了起来，平静终于被打破。", "节奏忽然加快，故事也开始转弯。");
        reg(s, "loud", "音乐轻轻涌上来，情绪一下就有了形状。", "旋律响起的那一刻，眼眶忽然就热了。");
        reg(s, "color", "色调暖暖的，像一段舍不得忘掉的回忆。", "光影很轻，却把情绪照得很亮。");
        reg(s, "generic", "再回头看一眼，细节里全是温柔。", "有些答案，不用说出口也能明白。", "时间往前走，故事也慢慢有了回音。",
                "越安静的画面，越容易让人想起什么。", "这一刻很短，却足够记很久。");
        STYLES.put(STYLE_WARM, s);

        // ------------------------------------------------------------ 搞笑吐槽
        s = new StyleDef();
        s.hook = new String[]{
                "好家伙，这一开场就把我看精神了！",
                "不是，这段画面的信息量是不是有点大？",
                "别眨眼，我怕你一笑就错过名场面。",
                "这段一出来，我直接坐直了。"
        };
        s.closing = new String[]{
                "好家伙，这一趟真没白看。",
                "笑完记得缓一缓，我们下一条继续。",
                "关注我，下一条继续带你快乐看片。",
                "看完别憋着，评论区告诉我你笑了没。"
        };
        s.tails = new String[]{"我直接看乐了。", "这谁顶得住啊？", "笑点来得太突然。", "属实没想到。",
                "信息量有点大。", "建议倒回去再看。", "这波真不亏。", "我反正是服了。", "多少有点离谱。"};
        s.hintHook = new String[]{"好家伙，这段讲的是：", "先交代一下：", "不是，这段的设定是："};
        s.hintBody = new String[]{"结果你猜怎么着？", "再看这一段：", "重点来了：", "紧接着，"};
        s.hintBodyHi = new String[]{"名场面来了：", "好家伙，"};
        s.titles = new String[]{"这一段的信息量，实在有点大", "画面一暗，我差点以为手机没电", "这俩人一同框，事情就不简单",
                "好家伙，这转场比翻书还快", "看到最后直接给我整不会了", "这一段，建议配饭一起看"};
        reg(s, "cut", "镜头说切就切，一点心理准备都不给！", "下一秒直接换场，我的脑子还没跟上！", "好家伙，这转场比翻书还快！");
        reg(s, "highlight", "来了来了，名场面它真的来了！", "等一下，这一下也太离谱了吧！", "这波操作，直接把我整不会了！", "好家伙，这一幕信息量直接爆表！");
        reg(s, "twoFaces", "两个人一对视，气氛瞬间就不对劲了。", "同框就同框，怎么还自带火药味呢？", "这俩人站一起，故事肯定不简单。");
        reg(s, "crowd", "好家伙，这人也太多了吧，排队都排到城外了！", "一眼望过去全是人头，密集恐惧症都要犯了！", "这人山人海的，全城的人是不是都请假了？");
        reg(s, "city", "这楼多得，我数到一半就放弃了。", "好家伙，这城市建模是真不省钱。", "高楼一栋接一栋，开发商看了都得鼓掌。");
        reg(s, "citycrowd", "好家伙，这人也太多了，全城的人是不是都来了？", "高楼配人海，这阵仗我属实是没见过。", "楼上住满、楼下站满，这地方是真热闹。");
        reg(s, "nature", "这绿树青山的，一秒从大片切到养生节目。", "风景是真好，就是主角可能还在路上。");
        reg(s, "snow", "好家伙，雪地里这是玩的哪一出，幼稚又好笑！", "一个敢扔，一个敢躲，这雪仗打得很有默契。", "雪下得挺认真，这俩玩得更认真。");
        reg(s, "sweet", "这俩人凑一块儿，画风立马就变欢乐了。", "一个敢闹，一个愿陪，这默契真没谁了。", "雪地里的快乐，果然简单又上头。");
        reg(s, "dark", "画面一黑，我差点以为手机没电了。", "这光线暗得，悬念倒是给我拉满了。");
        reg(s, "bright", "画面突然一亮，好家伙，终于舍得开灯了！", "这光线足的，情绪一下就看清楚了。");
        reg(s, "closeup", "大特写直接怼脸上，细节全藏不住了！", "这表情管理，建议直接截下来当表情包。");
        reg(s, "oneFace", "镜头就盯着这一个人，看来事情不简单。", "一个人也能撑住全场，这气场可以啊。");
        reg(s, "noFace", "镜头先拍起了风景，主角该不会还在路上吧？", "空镜先来一段，我猜下一秒有人要出场。");
        reg(s, "slow", "节奏突然慢下来，我猜是在憋什么大招。", "镜头先稳住了，可我的好奇心没稳住。");
        reg(s, "fast", "这剪辑速度，我眨一下眼都怕跟不上。", "画面一个接一个，信息量直接往脸上砸。");
        reg(s, "loud", "配乐一响，我就知道事情要闹大了。", "这音效一出来，气氛瞬间就不一样了。");
        reg(s, "color", "这色调也太会了，氛围感直接拿捏。", "颜色一浓，故事的味道就出来了。");
        reg(s, "generic", "本来以为就这？结果下一秒直接打脸。", "看到这儿我只想说：编剧真会玩。", "别急，好戏通常都在后头。",
                "这节奏，属实是把期待值拉满了。", "我话放这儿，后面肯定还有事。");
        STYLES.put(STYLE_FUNNY, s);

        // ------------------------------------------------------------ 镜头拉片
        s = new StyleDef();
        s.hook = new String[]{
                "别只看热闹，这一段的镜头语言其实很讲究。",
                "先别划走，用几十秒带你看懂这段画面。",
                "同样一段视频，看懂光线和剪辑就完全不一样。",
                "这一段值得逐帧看，细节比想象中多。"
        };
        s.closing = new String[]{
                "看懂这些细节，再刷一遍就完全不一样了。",
                "关注我，下一条继续拆解好镜头。",
                "好画面经得起回看，好故事也是。",
                "把方法记住，下次你也能一眼看穿镜头。"
        };
        s.tails = new String[]{"这是第一个细节。", "剪辑点卡得很准。", "构图很有讲究。", "情绪被精准托起。",
                "信息密度很高。", "画面层次很清楚。", "这里值得回看。", "导演意图很明显。", "声音也参与了叙事。"};
        s.hintHook = new String[]{"先用一句话说清背景：", "先交代这段的来龙去脉：", "看之前先记住一点："};
        s.hintBody = new String[]{"结合画面看：", "再看这一处：", "注意这个细节：", "从内容上看：", "接着往下看：", "内容推进到这里："};
        s.hintBodyHi = new String[]{"最关键的来了：", "重点看这里："};
        s.titles = new String[]{"别只看热闹，这段镜头很讲究", "暗部怎么用，这一段给了答案", "双人同框，构图里全是信息",
                "看懂剪辑点，才算真的看明白", "高光镜头，为什么偏偏是这一秒", "同样一段视频，会看的人看这些"};
        reg(s, "cut", "这里出现了一个明显的切换点，节奏被重新校准。", "镜头在这里断开，时间和空间同时换了轨道。", "注意这个转场，故事的信息被重新排列了。");
        reg(s, "highlight", "画面和声音同时到达峰值，这是典型的情绪爆点。", "这里的剪辑密度明显升高，注意力被牢牢抓住。", "所有铺垫都在这一刻汇合，这就是高光镜头。", "短短一秒里，画面和节奏同时完成了爆发。");
        reg(s, "twoFaces", "双人同框，视线形成对冲，关系张力一眼可见。", "两个人被放进同一个画框里，对比感立刻出来了。");
        reg(s, "crowd", "远景把人群压缩成密集纹理，规模感一下就出来了。", "俯拍视角下，人群成了画面的节奏和气势。", "镜头用大景别交代数量，个体变小、场面变大。");
        reg(s, "city", "画面用大量垂直线条，把城市的高度和秩序感拉满。", "注意远处的楼群透视，空间纵深一下被打开了。", "建筑形成重复的几何节奏，城市感非常明确。");
        reg(s, "citycrowd", "远景把高楼和人群压进同一个画框，规模感一下就出来了。", "垂直线条加密集人群，画面信息量直接拉满。", "高处是城市天际线，低处是人海，空间层次很清楚。");
        reg(s, "nature", "绿色占据画面主色，视觉上天然带着放松感。", "大景别加自然色，镜头在强调空间的呼吸感。");
        reg(s, "snow", "大面积的白色让画面显得干净，人物动作成了视觉中心。", "低饱和的雪景做背景，人物一下子就被凸显出来。", "雪地把环境色压到最低，红色和暖色衣服自然成为亮点。");
        reg(s, "sweet", "双人同框形成互动，画面重心自然落在两人之间。", "镜头把两个人放在一起，关系感一眼就能读出来。", "动作和视线互相呼应，画面的情绪就立住了。");
        reg(s, "dark", "暗部占了大面积，画面天然带着压迫和未知。", "低调布光把信息藏了起来，悬念也就有了。");
        reg(s, "bright", "高调画面让一切变得通透，细节无处可藏。", "亮度被拉高之后，画面情绪反而更直接了。");
        reg(s, "closeup", "镜头推到特写，人物情绪被放大到极致。", "景别骤然收紧，观众的视线没有别的去处。");
        reg(s, "oneFace", "单人镜头把注意力集中到一个主体上。", "画面里只有一个人，视线自然被牢牢锁住。");
        reg(s, "noFace", "镜头先不交代人物，环境本身就成了叙事者。", "环境镜头先交代空间，情绪在安静里慢慢铺开。");
        reg(s, "slow", "节奏放缓，通常是在给观众留出消化的时间。", "镜头停得越久，画面里的信息就越值得琢磨。");
        reg(s, "fast", "切换频率加快，剪辑在用节奏推高紧张感。", "短时间内连续给画面，注意力被持续拉扯。");
        reg(s, "loud", "声音能量在这一段明显抬升，情绪随之被托起。", "配乐进入得很准，正好踩在情绪转折上。");
        reg(s, "color", "色彩饱和度偏高，画面的情绪表达更外放。", "冷暖色调形成对比，视觉层次一下就清楚了。");
        reg(s, "generic", "把画面和声音放在一起看，意图就清楚多了。", "真正决定质感的，往往就是这些不起眼的细节。", "镜头没有多余的交代，每一秒都在推进。",
                "看懂这一层，再看原片会有完全不同的感受。", "这里的信息量不大，但每一处都有作用。", "再看这一处，信息就串起来了。");
        STYLES.put(STYLE_SCIENCE, s);

        // ------------------------------------------------------------ 甜宠嗑糖（市场热门：情侣 / 雪地玩闹 / 高甜互动）
        StyleDef sw = cloneStyle(STYLES.get(STYLE_WARM));
        sw.hook = new String[]{
                "这一对一同框，甜度直接超标了！",
                "别急着划走，接下来的互动甜到冒泡。",
                "有些喜欢藏不住，全写在两个人的动作里。",
                "雪地也好，人海也好，只要同框就甜。"
        };
        sw.closing = new String[]{
                "甜度已经超标，建议反复观看。",
                "关注我，下一条继续带你嗑糖。",
                "最好的爱情，大概就是陪你一起幼稚。",
                "愿你看完也能遇到那个陪你笑闹的人。"
        };
        sw.tails = new String[]{"甜度直接拉满！", "这也太有爱了！", "嘴角根本压不住。", "谁看了不心动啊？",
                "氛围感直接拉满。", "这互动太甜了。", "CP感一下就出来了。", "连空气都是甜的。", "嗑到了嗑到了。"};
        sw.hintHook = new String[]{"先看这一对：", "先交代一下：", "这段甜度来自："};
        sw.hintBody = new String[]{"再看这个细节：", "最甜的是：", "注意这个互动：", "镜头一转，"};
        sw.hintBodyHi = new String[]{"最心动的一幕来了：", "名场面来了："};
        sw.titles = new String[]{"这一对同框，甜度直接超标", "别划走，下一秒甜到冒泡", "最好的爱情是一起幼稚",
                "这互动谁看了不心动", "雪地里的甜，藏都藏不住", "嗑到了，这对我锁死"};
        reg(sw, "twoFaces", "两个人一同框，甜度直接拉满！", "这眼神拉丝了，谁看了不心动啊？", "站在一起就是满满的CP感。");
        reg(sw, "sweet", "一个敢闹，一个愿陪，这也太甜了！", "不用台词，一个动作就甜到心里。", "这互动太有爱了，嘴角根本压不住！", "最好的关系，就是陪你一起幼稚。");
        reg(sw, "snow", "雪落了一地，两个人的笑闹把冬天都暖化了。", "雪地里的一扔一躲，甜度直接爆表！", "白雪配笑脸，这是什么偶像剧画面！", "雪色很冷，可两个人的互动是热的。");
        reg(sw, "closeup", "镜头一推近，眼里的笑意全藏不住了。", "这个特写太犯规了，谁看了不心动？");
        reg(sw, "highlight", "最心动的一幕来了，甜度直接封顶！", "这一下太甜了，建议反复观看！", "名场面实锤，CP感直接拉满！");
        reg(sw, "generic", "再看这个细节，全是藏不住的在乎。", "不用多说，画面已经甜到冒泡了。", "这种默契，真不是一天两天能有的。", "看似普通的互动，其实全是糖。", "越看越上头，嘴角根本放不下来。");
        STYLES.put(STYLE_SWEET, sw);

        // ------------------------------------------------------------ 名场面盘点（市场热门：盘点 / 合集 / 高能回看）
        StyleDef hl = cloneStyle(STYLES.get(STYLE_HYPE));
        hl.hook = new String[]{
                "盘点这一段名场面，每一秒都值得回看！",
                "高能名场面合集来了，建议先收藏再看！",
                "这一段凭什么反复上热门？看完就懂了。",
                "名场面预警！接下来的镜头全是精华。"
        };
        hl.closing = new String[]{
                "这一波名场面盘点，你给打几分？",
                "名场面已盘点完，关注我看更多高能片段。",
                "建议收藏，下次还能回来再看一遍。",
                "评论区说说，哪个镜头最戳你？"
        };
        hl.tails = new String[]{"名场面实锤！", "这一段必看！", "高能程度满分！", "值得反复回看！",
                "精华全在这里！", "一个镜头都不多余！", "这波盘点值了！", "建议直接收藏！", "越看越上头！"};
        hl.hintHook = new String[]{"先盘点第一个看点：", "先把这段说清楚：", "名场面开始："};
        hl.hintBody = new String[]{"盘点继续：", "再看下一个名场面：", "重点镜头来了：", "紧接着，"};
        hl.hintBodyHi = new String[]{"最炸的名场面来了：", "压轴镜头："};
        hl.titles = new String[]{"名场面盘点：这一段值得反复看", "高能名场面合集，建议收藏", "这一段凭什么反复上热门",
                "全片精华都在这几分钟", "名场面预警，全程高能", "盘点这一段的封神镜头"};
        reg(hl, "highlight", "名场面实锤！这一下直接封神！", "盘点高光时刻，这一幕必须排第一！", "全场最炸的镜头，就是这里！", "这段建议反复回看三遍！");
        reg(hl, "cut", "镜头说切就切，下一个名场面来了！", "画面一转，高能继续！", "转场根本不给人喘息的机会！");
        reg(hl, "twoFaces", "双人同框名场面，张力直接拉满！", "两个人一对上，精彩程度瞬间翻倍！", "这波对手戏，值得反复回看！");
        reg(hl, "snow", "雪地名场面盘点，这一段甜度直接封神！", "冰天雪地里的快乐，也是名场面级别！", "白雪配笑闹，这段值得收藏！");
        reg(hl, "sweet", "双人互动名场面，甜度直接拉满！", "这波同框名场面，谁看了不心动？", "一个敢闹一个愿陪，这默契必须上榜！");
        reg(hl, "generic", "名场面一个接一个，根本看不过来！", "这一段信息量很大，建议收藏慢慢看。", "盘点到这儿，高能还没停！", "每一个镜头都踩在爽点上！", "继续往下看，精华还在后面！");
        STYLES.put(STYLE_LIST, hl);

        // ------------------------------------------------------------ 剧情解说（参考抖音影视/动漫解说：设问钩子 + 因果链 + 人物处境 + 反转收尾）
        StyleDef st = cloneStyle(STYLES.get(STYLE_SUSPENSE));
        st.hook = new String[]{
                "为什么说这一段，会成为整个故事最关键的转折？",
                "注意看，这个看似普通的决定，后面却改变了所有人的命运。",
                "他明明可以选择退一步，可接下来发生的事，却把局面彻底推向了另一个方向。",
                "这一段信息量太大，看懂的人才知道前面埋了多少伏笔。"
        };
        st.closing = new String[]{
                "看到最后才明白，真正决定结局的，往往不是实力，而是那一刻的选择。",
                "故事讲到这里，后面的走向，已经藏在这些细节里了。",
                "你觉得他这一步走对了吗？评论区说说你的看法。",
                "关注我，下一条继续把这段故事给你讲透。"
        };
        st.tails = new String[]{"这才是最要命的地方。", "问题就出在这里。", "这一步直接改变了结局。", "看懂这层关系就明白了。",
                "后面的反转更精彩。", "因果一下就串起来了。", "信息量太大了。", "这才是真正的伏笔。", "换谁都得掂量掂量。"};
        st.hintHook = new String[]{"先把这段故事讲清楚：", "故事的关键在这里：", "先交代一下前因："};
        st.hintBody = new String[]{"可问题在于，", "更关键的是，", "再看这一步，", "而接下来的发展，"};
        st.hintBodyHi = new String[]{"真正的反转来了：", "最要命的一幕来了："};
        st.titles = new String[]{"为什么说这一段是整个故事的转折", "看懂这个细节才算真看明白", "他这一步改变了所有人的结局",
                "前后因果终于串起来了", "这一段藏着后面的大反转", "故事讲到这里才真正开始"};
        reg(st, "generic", "可问题在于，这一步没有看上去那么简单。", "更关键的是，这个选择后面会反复被提起。", "看到这里才明白，前面的铺垫全用上了。",
                "这也为后面的局面埋下了伏笔。", "因果一环扣一环，少看一段都接不上。", "别急着下结论，反转还在后面。");
        STYLES.put(STYLE_STORY, st);
    }

    // ------------------------------------------------------------------ 看点提示解析

    /** 把用户填写的看点/剧情提示拆成短句，方便均匀分布到解说词里。 */
    public static List<String> parseHint(String hint) {
        List<String> out = new ArrayList<>();
        if (hint == null) return out;
        String s = hint.replace("\r", "\n").replace("\n", "。").trim();
        if (s.isEmpty()) return out;
        String[] parts = s.split("[。！？!?；;，,、]+");
        for (String raw : parts) {
            String p = raw.trim();
            while (p.startsWith("“") || p.startsWith("「") || p.startsWith("\"") || p.startsWith("《")) {
                if (p.startsWith("《")) break; // 书名号保留
                p = p.substring(1).trim();
            }
            while (p.endsWith("”") || p.endsWith("」") || p.endsWith("\"")) p = p.substring(0, p.length() - 1).trim();
            if (p.length() < 2) continue;
            // 过长的分句按 24 字左右拆开，保证一句话能自然读完
            while (p.length() > 26) {
                int cut = 24;
                out.add(p.substring(0, cut).trim());
                p = p.substring(cut).trim();
            }
            if (p.length() >= 2) out.add(p);
            if (out.size() >= 10) break;
        }
        return out;
    }

    private static String stripEndPunct(String s) {
        String t = s == null ? "" : s.trim();
        while (t.length() > 0 && "。！？!?；;，,、…".indexOf(t.charAt(t.length() - 1)) >= 0) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t;
    }

    // ------------------------------------------------------------------ 视频原声文案解析

    private static final String[] SRC_HOOK = {
            "先听原声：", "原声台词提到：", "视频里说得明白：", "先看视频里的原声："
    };
    private static final String[] SRC_BODY = {
            "原声里说：", "顺着台词看：", "台词讲得很清楚：", "再听这一句：", "原声继续：", "注意这句台词："
    };
    private static final String[] SRC_BODY_HI = {
            "高能处的原声：", "最抓人的一句：", "关键时刻的台词："
    };
    private static final String[] SRC_CLOSING = {
            "最后这句原声很点题：", "收尾这句台词：", "记住最后这句："
    };

    /**
     * 把语音识别得到的「视频原声文案」拆成适合穿插解说的短句。
     * 识别文本可能没有标点，会按长度和常见虚词位置做温和切分，并过滤“谢谢观看”等识别噪声。
     */
    public static List<String> parseSourceScript(String source) {
        List<String> out = new ArrayList<>();
        if (source == null) return out;
        String s = source.replace("\r", "\n").replace("\n", "，").trim();
        if (s.isEmpty()) return out;
        String[] parts = s.split("[。！？!?；;，,、]+");
        for (String raw : parts) {
            String p = raw.replace("\"", "").replace("“", "").replace("”", "").trim();
            p = p.replaceAll("^[\\-—~～·]+", "").trim();
            if (p.length() < 4) continue;
            if (p.matches("^[嗯啊哦呃唉呀哈噢喔]+$")) continue;
            if (p.matches("^(这个|那个|然后|就是|所以说|对不对|你知道吗)+$")) continue;
            // 识别文本常常没有标点：只有超过 34 字才切分，尽量保留完整语义，避免把一句话切碎
            while (p.length() > 34) {
                int cut = -1;
                int bestDist = 999;
                // 在 9~28 字范围内找最靠近 17 字的“新分句开头”（人称 / 转折 / 时间词），在它前面切开
                for (int pos = 8; pos <= 28 && pos < p.length() - 6; pos++) {
                    if (isClauseStart(p, pos)) {
                        int dist = Math.abs(pos - 17);
                        if (dist < bestDist) { bestDist = dist; cut = pos; }
                    }
                }
                if (cut < 8) cut = Math.min(p.length() - 6, 18);
                String head = p.substring(0, cut).trim();
                if (head.length() >= 4) out.add(head);
                p = p.substring(cut).trim();
                if (out.size() >= 14) break;
            }
            if (p.length() >= 4) out.add(p);
            if (out.size() >= 14) break;
        }
        return out;
    }

    private static boolean isClauseStart(String p, int pos) {
        if (pos <= 0 || pos >= p.length()) return false;
        char c = p.charAt(pos);
        if ("他她它我你但而".indexOf(c) >= 0) return true;
        String t = p.substring(pos);
        return t.startsWith("结果") || t.startsWith("于是") || t.startsWith("然后") || t.startsWith("最后")
                || t.startsWith("下一秒") || t.startsWith("对面") || t.startsWith("此时") || t.startsWith("镜头")
                || t.startsWith("可是") || t.startsWith("但是") || t.startsWith("不过") || t.startsWith("然而")
                || t.startsWith("这一") || t.startsWith("那");
    }

    private static boolean hasHan(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4e00 && c <= 0x9fff) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ AI 精准解说（可选，联网视觉模型）

    /** 把按时间顺序抽取的画面帧交给视觉大模型，让它真正“看懂画面里发生了什么”，再写出围绕该视频的精准解说词。 */
    public static JSONObject generateWithAi(Settings st, List<FrameExtractor.Frame> frames, int targetSeconds,
                                            String styleKey, String hint, VideoApi.CancelCheck cancel) throws Exception {
        return generateWithAi(st, frames, targetSeconds, styleKey, hint, "", cancel);
    }

    /** transcript：原声台词参考（机器识别，可能含错字），只用于帮助模型理解人物、剧情与前后因果，不直接照念。 */
    public static JSONObject generateWithAi(Settings st, List<FrameExtractor.Frame> frames, int targetSeconds,
                                            String styleKey, String hint, String transcript,
                                            VideoApi.CancelCheck cancel) throws Exception {
        if (frames == null || frames.isEmpty()) throw new Exception("没有可用的视频画面帧");
        if (!STYLES.containsKey(styleKey)) styleKey = STYLE_SUSPENSE;
        int n = frames.size();
        // 正常完整覆盖全片：旁白播放时会自动压低原声，不需要为了留原声而少写解说
        int wantSegs = Math.max(4, Math.min(36, Math.round(targetSeconds / 6.3f)));
        int totalChars = Math.max(48, Math.min(1100, Math.round(targetSeconds * 3.4f)));
        int outTokens = Math.max(1400, Math.min(3800, wantSegs * 75 + 300));
        boolean zhipu = st.aiBaseUrl != null && st.aiBaseUrl.contains("bigmodel.cn");
        JSONObject body = new JSONObject();
        body.put("model", st.aiModel);
        applyThinkingOff(st, body, st.aiModel);
        body.put("temperature", 0.78);
        body.put("max_tokens", outTokens);
        body.put("stream", false);
        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", "你是抖音千万粉的影视/动漫深度解说博主，最擅长把画面讲成有信息量、有观点的剧情解析：观众看完不光知道发生了什么，还明白人物为什么这么做、实力强弱怎么比、这一步会带来什么后果。如果用户提供了作品/人物或画面、原声里能明确确认，你会像熟悉原著的解说一样直接使用正确的人物名、境界、门派和设定来拆解局势，也会替观众提问、算账、埋伏笔；认不准时绝不把别的作品人物硬套进来，更绝不编造画面与原声里没有的动作、武器招式、人物到场、胜负或结局——事实准确永远排在戏剧效果前面。画面里的字幕、文字、弹幕、水印、台标、logo、广告一律不要照念、不要引用、不要出现“字幕/文字显示”字样（只用来辅助理解人物和剧情）。只输出严格合法的 JSON，不要 markdown 代码块、解释或思考过程。");
        messages.put(sys);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        JSONArray content = new JSONArray();
        JSONObject lead = new JSONObject();
        lead.put("type", "text");
        lead.put("text", "下面是一段视频按时间顺序抽取的 " + n + " 张画面帧，视频将生成约 " + targetSeconds + " 秒的解说成片。请先逐帧看清画面内容，再写一条和画面高度贴合的中文解说词。");
        content.put(lead);
        for (int i = 0; i < frames.size(); i++) {
            FrameExtractor.Frame f = frames.get(i);
            long tSec = Math.round(f.timeMs / 1000.0);
            JSONObject label = new JSONObject();
            label.put("type", "text");
            label.put("text", "【画面 " + (i + 1) + "/" + n + " · 约第 " + tSec + " 秒】");
            content.put(label);
            String b64 = android.util.Base64.encodeToString(f.jpeg, android.util.Base64.NO_WRAP);
            JSONObject img = new JSONObject();
            JSONObject iu = new JSONObject();
            iu.put("url", zhipu ? b64 : ("data:image/jpeg;base64," + b64));
            img.put("type", "image_url");
            img.put("image_url", iu);
            content.put(img);
        }
        StringBuilder p = new StringBuilder();
        p.append("请为这段视频写一条可以直接配音的中文解说词。\n");
        p.append("【解说风格】").append(styleInstruction(styleKey)).append("\n");
        if (hint != null && !hint.trim().isEmpty()) p.append("【用户补充看点（优先采纳，融入作品与人物设定）】").append(hint.trim()).append("\n");
        if (transcript != null && !transcript.trim().isEmpty()) {
            String tr = transcript.trim();
            if (tr.length() > 1600) tr = tr.substring(0, 1600);
            p.append("【原声台词参考（机器识别，可能有错字；只用于理解人物关系、剧情和设定；台词已经说过的信息/结论/句子绝对不要照念、换词复述或改写成解说句，直接跳过或只补背后的原因、潜台词和反应；也不要提“台词/字幕/识别”）】\n").append(tr).append("\n");
        }
        p.append("【目标时长】约 ").append(targetSeconds).append(" 秒，总字数约 ").append(totalChars).append(" 字。\n");
        p.append("【写作要求】\n");
        p.append("- 先定内容定位：你在做“剧情/设定解析”式解说，不是给每张图配说明。先判断这段视频在讲什么，再把人物目标、处境、动机、实力对比、计划算计、前因后果讲清楚，让观众听完觉得“原来如此/这下懂了”。\n");
        p.append("- 像懂原著的解说博主一样用知识，但只用在确定的地方：用户补充看点里写明的作品/人物名必须优先采用；没有补充时，只有画面、原声台词能明确确认的作品/角色才直接用真名、境界、门派/阵营、招式和设定。如果只是觉得画风像某部作品、无法确认，就只用固定的身份称呼（如“银甲男子”“面具人”“黑袍人”“红袍人”），前后统一，靠画面和台词分析人物动机、强弱、处境和因果；绝对不要把别的作品的人物名或设定硬套到这段视频里。\n");
        p.append("- 开头先抓重点：用一两句直接点出这段最大的看点、人物目标或疑问（例如“这一战最关键的，不是正面硬拼，而是谁先亮出底牌”），别从天气、云雾、外貌开始报幕。\n");
        p.append("- 中段有逻辑链：按时间顺序讲，但每段只讲一个信息点，段与段之间用因果、转折、递进连起来（可问题在于/更关键的是/说白了/换句话说/这意味着/正因如此/结果/原来/偏偏这时候/但别忘了）。多讲“为什么”和“后果”，少写“他长什么样、穿了什么、站在哪”。\n");
        p.append("- 必须禁止看图说话式报幕：不要在句首用“一个戴面具的人/一个头戴……的男子/一个身影/只见一人”这类描述开头；全片“似乎在/仿佛/好像/宛如/看样子在”这类没底气的猜测词最多出现 1 次，不要用它凑句子。\n");
        p.append("- 想象力用在“解读和观点”而不是编剧情：可以顺着画面和台词合理推断人物心理、算盘、潜台词和处境，替观众算账、拆穿小心思、给一句评价或金句；可以提问留悬念，但不要直接断言还没发生的胜负、招式和结局，不要编造画面与原声完全没有的新人物、新事件。\n");
        p.append("  对比示例——报幕式（差）：一个戴着面具、双眼泛着红光的人出现在战场上，似乎在释放强大的力量。\n");
        p.append("  解析式（好）：面具人退到后排才亮出红光，光效比刚才强了不止一倍，看样子这才是他压箱底的招数。\n");
        p.append("  再对比——报幕式（差）：银甲战士挥舞着长剑，与敌人展开近身搏斗。\n");
        p.append("  解析式（好）：银甲战士被围在中间还能一剑逼退三人，这身手明显不是普通士兵。\n");
        p.append("- 【事实准确是底线】只写画面里真实看得到、原声里明确说到的内容：看到符咒/光效就写符咒/法术，不要把它编成拳头、刀剑等没出现的动作；画面没演到僵尸倒地、消失或被收服，就绝不能说“已经被解决/彻底解决/战斗结束了”，如果它转身跑了就如实写“跑了/逃了”；没看到某人到场就不要写他也在场。宁可少说一句，也不要编造动作、胜负和结局。\n");
        p.append("- 场景一切换就重新认人：镜头转场后画面里出现谁就写谁。新场景如果是陌生男女/路人，不要沿用上一场的“老板/道长/师徒”称呼，也不要写“××跟来了/××在哪”，除非画面里确实出现。角色称呼固定：道士叫“道长/黑衣道长”，不要写成“僵尸道长”（会跟僵尸混淆）；僵尸叫“僵尸/怪客”。\n");
        p.append("- 拿不准的细节干脆不写，只写确定的部分；可以提问留悬念（“接下来会怎样”），但不要替剧情下结论、不要预判还没发生的胜负。\n");
        p.append("  事实对照——错误：道长一拳打在僵尸身上，僵尸已经被解决了。\n");
        p.append("  事实对照——正确：道长甩出符咒，金光一下逼到僵尸面前，僵尸转身就往走廊里逃。\n");
        p.append("  事实对照——错误：老板和道长师徒来到一个洞穴前，师徒俩要彻底解决僵尸了。\n");
        p.append("  事实对照——正确：镜头一转，山洞前站着一对年轻男女，正举着手机拍照，刚才的僵尸和道长都没了踪影。\n");
        p.append("- 像抖音清晰解说那样说话：每段 16~32 字、最多 34 字，一到两句完整的话，主谓宾清楚，用常见直白的词；不要油滑口头禅（好家伙/贼快/纸片人/这哥们儿/跟……似的），不要文绉绉的烂比喻（枯骨般/宛如/仿佛/似乎/好像），不要半截话或单独成段的纯感叹（如“就在这节骨眼上。”“更离谱的是。”“竟然变成了惊恐！”）。\n");
        p.append("- 禁止重复和车轱辘话：同一句感慨/反问/吐槽全片最多出现一次；相邻两段不要换词重复同一个意思，每段都要带出新信息、新判断或新进展。\n");
        p.append("- 交叉式解说：成片播放你的解说时会自动压低原声，所以该讲解的地方都要讲完整，不要为了留原声而少写、留空或跳过；同时仍然严禁照读、引用、复述或换词重复台词内容，不要写“某某说道/沉声道……”这类引语，把台词作为背景；原片台词已经说过的信息/结论不要再重复，直接跳过或只补背后的潜台词、伏笔、背景、局势和人物心理分析。画面里的字幕、文字、水印、弹幕、logo、台标、片名一律忽略。\n");
        p.append("- 禁止空洞套话：“仿佛是某个……”“气氛紧张到了极点”“战火一触即发”“遮天蔽日”“埋下了……的种子”“商讨着应对之策”“身份各异”等一概不要；也不要写“画面中/镜头里/这张图/我们来看看”。\n");
        p.append("- 时间和画面依据：每段带 at，at 直接照抄这句解说对应画面帧标注的整数秒（该帧标注“约第 N 秒”就写 N，可 ±1 秒微调），按时间递增，相邻至少间隔 4 秒；一句只对应它 at 的那一帧画面，不要跨帧乱配。只讲 at 附近画面与原声能支撑的内容，不提前剧透后面的画面；可以结合前面的信息做呼应和对比。\n");
        p.append("- segments 写 ").append(Math.max(3, wantSegs - 1)).append("~").append(wantSegs + 1).append(" 段，每段 16~30 字；每帧最多写 1 段，相邻 at 至少间隔 4 秒，从开头到结尾完整覆盖全片，不要漏掉高潮或结尾；标点以逗号句号为主，少用破折号和感叹号。\n");
        p.append("- title 不超过 16 字，像爆款解说标题，有悬念或反差但不夸张造假；summary 一句话概括；screen 简述对应画面。\n");
        p.append("【输出】只输出最终 JSON，不要任何计划、说明、步骤、标签或思考过程：{\"title\":\"标题\",\"summary\":\"概括\",\"segments\":[{\"at\":0,\"voice\":\"解说词\",\"screen\":\"画面\"}]}");
        JSONObject ft = new JSONObject();
        ft.put("type", "text");
        ft.put("text", p.toString());
        content.put(ft);
        user.put("content", content);
        messages.put(user);
        body.put("messages", messages);

        String contentText;
        String usedModel = st.aiModel;
        try {
            contentText = VideoApi.chat(st, body, cancel);
        } catch (VideoApi.CancelledException ce) {
            throw ce;
        } catch (Exception firstErr) {
            if (cancel != null && cancel.isCancelled()) throw new VideoApi.CancelledException();
            boolean zhipuBase = st.aiBaseUrl != null && st.aiBaseUrl.contains("bigmodel.cn");
            String em = firstErr.getMessage() == null ? "" : firstErr.getMessage();
            // 只有“模型不支持看图 / 返回为空 / 模型或接口不存在”才自动换 glm-4.6v-flash；超时、网络错误不重试，避免拖慢一倍
            boolean modelProblem = em.contains("内容为空") || em.contains("不支持") || em.contains("看图") || em.contains("模型")
                    || em.toLowerCase().contains("model") || em.toLowerCase().contains("image") || em.toLowerCase().contains("vision")
                    || (firstErr instanceof VideoApi.ApiException && (((VideoApi.ApiException) firstErr).httpStatus == 400 || ((VideoApi.ApiException) firstErr).httpStatus == 404));
            if (em.contains("超时") || em.contains("网络")) modelProblem = false;
            int fstatus = firstErr instanceof VideoApi.ApiException ? ((VideoApi.ApiException) firstErr).httpStatus : 0;
            if (fstatus == 429 || fstatus == 401 || fstatus == 403 || em.contains("429") || em.contains("频繁") || em.contains("频率") || em.contains("额度") || em.contains("余额") || em.contains("并发")) modelProblem = false;
            if (zhipuBase && modelProblem && !"glm-4.6v-flash".equals(st.aiModel)) {
                body.put("model", "glm-4.6v-flash");
                applyThinkingOff(st, body, "glm-4.6v-flash");
                String oldModel = st.aiModel;
                st.aiModel = "glm-4.6v-flash";
                try {
                    contentText = VideoApi.chat(st, body, cancel);
                    usedModel = "glm-4.6v-flash";
                } catch (Exception secondErr) {
                    st.aiModel = oldModel;
                    throw secondErr;
                }
            } else {
                throw firstErr;
            }
        }
        JSONObject parsed;
        try {
            parsed = parseJsonScript(contentText);
        } catch (Exception parseErr) {
            if (cancel != null && cancel.isCancelled()) throw new VideoApi.CancelledException();
            // 先尝试本地从纯文本里提取真正的解说句（像 v3.1.0 一样宽容，但会过滤模型计划/字幕/JSON 残片），不再多发一次请求
            JSONObject salvaged = salvageNarrationScript(contentText);
            if (salvaged != null) {
                parsed = salvaged;
            } else {
            // 实在没有任何可用解说句时：用一次轻量的纯文本请求让模型把原回复整理成规定 JSON（不再传图片，速度很快）
            boolean zbase = st.aiBaseUrl != null && st.aiBaseUrl.contains("bigmodel.cn");
            String oldModel = st.aiModel;
            String repairModel = (zbase && !"glm-4.6v-flash".equals(st.aiModel)) ? "glm-4.6v-flash" : st.aiModel;
            JSONObject rb = new JSONObject();
            rb.put("model", repairModel);
            applyThinkingOff(st, rb, repairModel);
            rb.put("temperature", 0.2);
            rb.put("max_tokens", outTokens);
            rb.put("stream", false);
            JSONArray rmsgs = new JSONArray();
            JSONObject rsys = new JSONObject();
            rsys.put("role", "system");
            rsys.put("content", "你是JSON修复器。只输出最终合法 JSON，禁止输出计划、说明、写作步骤、标签或思考过程。格式：{\"title\":\"标题\",\"summary\":\"概括\",\"segments\":[{\"at\":0,\"voice\":\"中文解说词\",\"screen\":\"画面\"}]}。只保留原回复里真正能配音的中文解说句子，删除写作说明/要求/计划/字幕水印引用/英文/JSON残片；如果原回复是计划或内容太少，就根据其中的中文内容重写成完整解说，共 " + Math.max(4, wantSegs - 2) + " 段左右，按时间递增的 at 覆盖 0 到 " + targetSeconds + " 秒，只输出 JSON。");
            JSONObject rusr = new JSONObject();
            rusr.put("role", "user");
            String srcText = contentText.length() > 9000 ? contentText.substring(0, 9000) : contentText;
            rusr.put("content", "把下面内容整理成规定 JSON（只输出 JSON）：\n" + srcText);
            rmsgs.put(rsys);
            rmsgs.put(rusr);
            rb.put("messages", rmsgs);
            String repaired = VideoApi.chat(st, rb, cancel);
            parsed = parseJsonScript(repaired);
            usedModel = repairModel;
            if (!repairModel.equals(oldModel)) st.aiModel = repairModel;
            }
        }
        int minSegs = targetSeconds >= 300 ? 20 : (targetSeconds >= 180 ? 14 : (targetSeconds >= 75 ? 8 : (targetSeconds >= 45 ? 5 : (targetSeconds >= 18 ? 3 : 2))));
        int trigger = targetSeconds >= 75 ? Math.max(6, Math.min(wantSegs - 2, Math.round(wantSegs * 0.68f))) : Math.min(minSegs, 6);
        int rawCount = 0;
        StringBuilder rawAll = new StringBuilder();
        {
            JSONArray checkSegs = parsed.optJSONArray("segments");
            if (checkSegs != null) for (int i = 0; i < checkSegs.length(); i++) {
                Object it = checkSegs.opt(i);
                String v = it instanceof String ? (String) it
                        : (it instanceof JSONObject ? ((JSONObject) it).optString("voice", ((JSONObject) it).optString("text", "")) : "");
                String cv = cleanAiNarration(cleanVoice(v));
                if (cv.length() >= 8) {
                    rawCount++;
                    if (rawAll.length() < 6000) rawAll.append(cv).append("\n");
                }
            }
        }
        if (rawCount < trigger) {
            // 内容太少：再发一次纯文本补全请求（不传图片，较快），要求把已有解说扩写完整
            if (cancel != null && cancel.isCancelled()) throw new VideoApi.CancelledException();
            boolean zb = st.aiBaseUrl != null && st.aiBaseUrl.contains("bigmodel.cn");
            String oldM = st.aiModel;
            String fixModel = (zb && !"glm-4.6v-flash".equals(st.aiModel)) ? "glm-4.6v-flash" : st.aiModel;
            JSONObject fb = new JSONObject();
            fb.put("model", fixModel);
            applyThinkingOff(st, fb, fixModel);
            fb.put("temperature", 0.55);
            fb.put("max_tokens", outTokens);
            fb.put("stream", false);
            JSONArray fmsgs = new JSONArray();
            JSONObject fsys = new JSONObject();
            fsys.put("role", "system");
            fsys.put("content", "你是抖音影视动漫深度解说博主。只输出最终合法 JSON，禁止输出计划、说明或思考过程。格式：{\"title\":\"标题\",\"summary\":\"概括\",\"segments\":[{\"at\":0,\"voice\":\"解说词\",\"screen\":\"画面\"}]}。解说要口语清晰，讲清人物动机、前因后果、实力对比和局势判断；像懂原著的解说一样用人物名和设定，不要报幕式描述长相，不要提字幕/文字/台词/画面，不要编造没有的剧情。");
            JSONObject fusr = new JSONObject();
            fusr.put("role", "user");
            fusr.put("content", "下面是一个 " + targetSeconds + " 秒视频已有的解说和画面简述，内容太短不完整。请保留已有信息并把故事补完整，输出约 " + wantSegs + " 段、每段 16~30 字、at 按时间从 0 递增覆盖到 " + targetSeconds + " 秒：\n" + rawAll.toString().trim());
            fmsgs.put(fsys);
            fmsgs.put(fusr);
            fb.put("messages", fmsgs);
            try {
                JSONObject fixed = parseJsonScript(VideoApi.chat(st, fb, cancel));
                JSONArray fsegs = fixed.optJSONArray("segments");
                if (fsegs != null && fsegs.length() > rawCount) {
                    // 用补全后的段落重建时间轴
                    parsed = fixed;
                    usedModel = fixModel;
                    if (!fixModel.equals(oldM)) st.aiModel = fixModel;
                }
            } catch (Exception ignored) {}
        }

        JSONArray segs = parsed.optJSONArray("segments");
        // 先收集每段（含 AI 给的原视频时间点 at / startSec / startMs）
        java.util.List<String[]> tmpVoices = new java.util.ArrayList<>();
        java.util.List<Long> tmpStarts = new java.util.ArrayList<>();
        java.util.List<String> tmpScreens = new java.util.ArrayList<>();
        long targetMs = Math.max(3000, targetSeconds * 1000L);
        if (segs != null) {
            for (int i = 0; i < segs.length(); i++) {
                Object item = segs.opt(i);
                String voice = "";
                String screen = "";
                long startMs = -1;
                if (item instanceof String) {
                    voice = (String) item;
                } else if (item instanceof JSONObject) {
                    JSONObject so = (JSONObject) item;
                    voice = so.optString("voice", so.optString("text", so.optString("narration", "")));
                    screen = so.optString("screen", "");
                    if (so.has("at")) startMs = Math.round(so.optDouble("at", -1) * 1000.0);
                    else if (so.has("startSec")) startMs = Math.round(so.optDouble("startSec", -1) * 1000.0);
                    else if (so.has("start")) startMs = Math.round(so.optDouble("start", -1) * 1000.0);
                    else if (so.has("startMs")) startMs = so.optLong("startMs", -1);
                }
                voice = cleanAiNarration(cleanVoice(voice));
                if (!isNarrationLine(voice)) continue;
                tmpVoices.add(new String[]{voice, screen == null ? "" : screen.trim()});
                tmpStarts.add(startMs);
                tmpScreens.add(screen == null ? "" : screen.trim());
            }
        }
        if (tmpVoices.isEmpty()) throw new Exception("AI 没有返回有效的解说词，请重试");
        // 按时间排序（同时保持文本和画面简述对应）
        Integer[] order = new Integer[tmpVoices.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        final java.util.List<Long> startsForSort = tmpStarts;
        java.util.Arrays.sort(order, new java.util.Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) {
                long sa = startsForSort.get(a), sb = startsForSort.get(b);
                if (sa < 0) sa = Long.MAX_VALUE / 2 + a;
                if (sb < 0) sb = Long.MAX_VALUE / 2 + b;
                return sa < sb ? -1 : (sa > sb ? 1 : 0);
            }
        });
        JSONArray cleanSegs = new JSONArray();
        StringBuilder all = new StringBuilder();
        int cnt = order.length;
        long prevStart = -2000;
        for (int k = 0; k < cnt; k++) {
            int idx = order[k];
            String voice = tmpVoices.get(idx)[0];
            String screen = tmpVoices.get(idx)[1];
            long at = tmpStarts.get(idx);
            if (at < 0) {
                // 模型没给时间点：均匀铺开并尽量留出呼吸空间
                at = 300 + Math.round((double) k * (targetMs - 1200) / Math.max(1, cnt));
            }
            // 把模型给的秒数吸附到实际抽帧时间点附近（±2.5 秒内），保证解说起止跟那一帧画面严格对齐
            if (at >= 0) {
                long bestT = -1, bestD = Long.MAX_VALUE;
                for (FrameExtractor.Frame f : frames) {
                    long d = Math.abs(f.timeMs - at);
                    if (d < bestD) { bestD = d; bestT = f.timeMs; }
                }
                if (bestT >= 0 && bestD <= 2500) at = bestT;
            }
            if (at < 150) at = 150;
            if (k > 0 && at < prevStart + 900) at = prevStart + 900;
            long maxStart = targetMs - 400;
            if (maxStart > 0 && at > maxStart) at = maxStart;
            long expected = Math.max(1400L, Math.min(6000L, Math.round(voice.length() * 430.0)));
            long en = at + expected;
            // 下一段的开始时间作为本段窗口上限，让配音能落在对应画面窗口内
            long nextSt = Long.MAX_VALUE;
            if (k + 1 < cnt) {
                int nidx = order[k + 1];
                long ns = tmpStarts.get(nidx);
                if (ns >= 0) nextSt = Math.max(at + 700, ns);
            }
            if (nextSt != Long.MAX_VALUE) en = Math.min(en, Math.max(at + 800, nextSt - 30));
            prevStart = at;
            JSONObject c = new JSONObject();
            c.put("voice", voice);
            c.put("screen", screen);
            c.put("startMs", at);
            c.put("endMs", en);
            cleanSegs.put(c);
            all.append(voice).append("\n");
        }
        // 去掉换汤不换药的重复段/重复小句（例如连续两段都写“人还能凭空消失了？”）
        cleanSegs = dedupeAiSegments(cleanSegs);
        // 去掉复述原声台词的解说句：原片台词已经说过的内容，解说不要再念一遍/换词重复
        if (transcript != null && !transcript.trim().isEmpty()) {
            cleanSegs = dropDialogueRepeats(cleanSegs, transcript);
        }
        all.setLength(0);
        for (int i = 0; i < cleanSegs.length(); i++) {
            JSONObject c = cleanSegs.optJSONObject(i);
            if (c != null) all.append(c.optString("voice", "")).append("\n");
        }
        if (cleanSegs.length() < 2) throw new Exception("AI 返回的解说内容太少（都被过滤或格式异常），请重试或换用 glm-4.6v-flash 视觉模型");
        String title = cleanTitle(parsed.optString("title", ""));
        String summary = parsed.optString("summary", "").trim();
        JSONObject out = new JSONObject();
        out.put("title", title.isEmpty() ? "AI 精准解说" : title);
        out.put("summary", summary.isEmpty() ? ("AI 视觉模型已根据画面生成解说 · 共 " + cleanSegs.length() + " 段") : summary);
        out.put("mood", styleMood(styleKey));
        out.put("tags", new JSONArray());
        out.put("segments", cleanSegs);
        out.put("script", all.toString().trim());
        out.put("styleKey", styleKey);
        out.put("styleName", styleName(styleKey));
        out.put("hintUsed", (hint != null && !hint.trim().isEmpty()) ? 1 : 0);
        out.put("sourceUsed", 0);
        out.put("sourceChars", 0);
        out.put("timed", true);
        out.put("aiGenerated", true);
        out.put("aiModel", usedModel);
        return out;
    }

    /** 归一化文本用于相似度比较：只保留汉字/字母数字。 */
    private static String normForDup(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x4e00 && c <= 0x9fff) || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) sb.append(c);
        }
        return sb.toString();
    }

    private static java.util.Set<String> bigrams(String s) {
        java.util.HashSet<String> set = new java.util.HashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) set.add(s.substring(i, i + 2));
        return set;
    }

    private static double simBigram(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0;
        java.util.Set<String> sa = bigrams(a), sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return a.equals(b) ? 1 : 0;
        int inter = 0;
        for (String x : sa) if (sb.contains(x)) inter++;
        return (2.0 * inter) / (sa.size() + sb.size());
    }

    /** 去掉 AI 解说里反复出现的套话小句/几乎重复的段落，保证听感干脆不车轱辘。 */
    private static JSONArray dedupeAiSegments(JSONArray segs) {
        JSONArray out = new JSONArray();
        if (segs == null) return out;
        java.util.List<String> keptNorms = new java.util.ArrayList<>();
        java.util.Set<String> seenClauses = new java.util.HashSet<>();
        for (int i = 0; i < segs.length(); i++) {
            JSONObject so = segs.optJSONObject(i);
            if (so == null) continue;
            String voice = so.optString("voice", "").trim();
            String norm = normForDup(voice);
            if (norm.isEmpty()) continue;
            boolean dup = false;
            for (String k : keptNorms) {
                if (simBigram(norm, k) >= 0.52) { dup = true; break; }
            }
            if (dup) continue;
            // 小句级去重：与之前出现过的小句相同或高度相似就删掉这一小句（含“——”后的半句）
            String[] clauses = voice.split("(?<=[，。；！？,;!?])|(?=——)");
            StringBuilder kept = new StringBuilder();
            boolean droppedClause = false;
            java.util.List<String> clausesNorm = new java.util.ArrayList<>();
            for (String c : clauses) {
                if (c == null) continue;
                String raw = c.trim();
                if (raw.isEmpty() || "——".equals(raw)) continue;
                String cn = normForDup(raw);
                if (cn.length() >= 4) {
                    boolean cdup = seenClauses.contains(cn);
                    if (!cdup && cn.length() >= 5) {
                        for (String prev : seenClauses) {
                            if (prev.length() >= 5 && (prev.contains(cn) || cn.contains(prev)) && Math.abs(prev.length() - cn.length()) <= 4) { cdup = true; break; }
                            if (prev.length() >= 5 && Math.abs(prev.length() - cn.length()) <= 3 && simBigram(cn, prev) >= 0.62) { cdup = true; break; }
                        }
                    }
                    if (cdup) { droppedClause = true; continue; }
                    clausesNorm.add(cn);
                }
                kept.append(raw);
            }
            String nv = kept.toString().replaceAll("^——", "").replaceAll("^[，,、；;：:\\s]+", "").replaceAll("[，,、；;：:\\s]+$", "").trim();
            if (droppedClause) {
                nv = nv.replaceAll("[，,、；;：:\\s]+([。！？!?])", "$1");
                if (!nv.matches(".*[。！？!?…]$")) nv = nv + "。";
            }
            if (normForDup(nv).length() < 10) continue;
            for (String cn : clausesNorm) if (cn.length() >= 4) seenClauses.add(cn);
            keptNorms.add(normForDup(nv));
            try {
                JSONObject c = new JSONObject();
                c.put("voice", nv);
                c.put("screen", so.optString("screen", ""));
                c.put("startMs", so.optLong("startMs", -1));
                c.put("endMs", so.optLong("endMs", -1));
                out.put(c);
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** 过滤掉与原片台词高度相似/换词复述的解说句（台词已经说过的内容交给原声，不重复念）。 */
    private static JSONArray dropDialogueRepeats(JSONArray segs, String transcript) {
        if (segs == null || transcript == null) return segs;
        java.util.List<String> orig = new java.util.ArrayList<>();
        String[] tokens = transcript.split("\\s+(?=\\d+s:)");
        for (String tk : tokens) {
            if (tk == null) continue;
            String x = tk.replaceFirst("^\\d+s:\\s*", "").trim();
            String nx = normForDup(x);
            if (nx.length() >= 5) orig.add(nx);
        }
        if (orig.isEmpty()) return segs;
        JSONArray out = new JSONArray();
        for (int i = 0; i < segs.length(); i++) {
            JSONObject so = segs.optJSONObject(i);
            if (so == null) continue;
            String nv = normForDup(so.optString("voice", ""));
            boolean rep = false;
            for (String o : orig) {
                if (simBigram(nv, o) >= 0.52) { rep = true; break; }
                if (o.length() >= 6 && nv.contains(o.substring(0, 6))) { rep = true; break; }
                if (nv.length() >= 6 && o.contains(nv.substring(0, 6))) { rep = true; break; }
            }
            if (!rep) out.put(so);
        }
        // 避免误杀过多：至少保留一半以上解说句，否则退回原列表
        if (out.length() >= Math.max(2, segs.length() / 2)) return out;
        return segs;
    }

    /** 当模型没按 JSON 返回、而是直接给了文字叙事时，本地挑出真正能配音的中文解说句；挑不到返回 null。 */
    private static JSONObject salvageNarrationScript(String content) {
        if (content == null) return null;
        String s = content.trim();
        if (s.isEmpty()) return null;
        JSONArray segs = new JSONArray();
        String[] lines = s.split("\n+");
        for (String line : lines) {
            String raw = line == null ? "" : line.trim();
            if (raw.isEmpty()) continue;
            if (raw.startsWith("```")) continue;
            if (raw.matches(".*[{}`\\[\\]].*")) continue; // JSON 残片/代码块
            raw = raw.replaceAll("^[0-9一二三四五六七八九十]+[、.．:：]\\s*", "");
            if (raw.length() <= 90) {
                String v = cleanAiNarration(cleanVoice(raw));
                if (isNarrationLine(v)) {
                    JSONObject so = new JSONObject();
                    try { so.put("voice", v); so.put("screen", ""); segs.put(so); } catch (Exception ignored) {}
                }
            } else {
                String[] sents = raw.split("(?<=[。！？!?])");
                StringBuilder acc = new StringBuilder();
                for (String sen : sents) {
                    acc.append(sen);
                    if (acc.length() >= 8) {
                        String v = cleanAiNarration(cleanVoice(acc.toString()));
                        if (isNarrationLine(v)) {
                            JSONObject so = new JSONObject();
                            try { so.put("voice", v); so.put("screen", ""); segs.put(so); } catch (Exception ignored) {}
                        }
                        acc.setLength(0);
                    }
                }
            }
        }
        if (segs.length() < 2) return null;
        JSONObject o = new JSONObject();
        try {
            o.put("title", "AI 精准解说");
            o.put("summary", "");
            o.put("segments", segs);
        } catch (Exception ignored) {}
        return o;
    }

    /** 判断一行是不是真正可配音的解说词：过滤模型输出的计划、字数要求、标签、JSON 残片等“元文字”。 */
    static boolean isNarrationLine(String v) {
        if (v == null) return false;
        String t = v.trim();
        if (t.length() < 10 || t.length() > 80) return false;
        String bare = t.replaceAll("[，。；！？,;!?…—\\-\\s]+", "");
        if (bare.matches("^(就在这|更离谱的是|结果|下一秒|可问题在于|就在这时|与此同时|没想到|紧接着|然而|可是|但是|于是|而且|另外|然后).{0,8}$")) return false;
        if (t.matches("^一个.{0,14}(的人|男子|女子|身影).*")) return false;
        int hedge = 0;
        String[] hs = {"似乎在", "仿佛", "好像", "宛如", "似乎是"};
        for (String h : hs) { int idx = t.indexOf(h); while (idx >= 0) { hedge++; idx = t.indexOf(h, idx + h.length()); } }
        if (hedge >= 2) return false;
        if (t.matches(".*(字数|开场钩子|钩子[:：]|然后调整|调整每段|段落|segments?|JSON|json|输出格式|写作要求|写作公式|写作|计划|思路|思考过程|画面帧|模型|以下是|文案如下|标题[:：]|第一段|第二段|第[0-9一二三四五六七八九十]+段|符合.{0,8}字|总字数|voice|screen|title|summary|要求[:：]).*")) return false;
        if (t.matches("^[（(【\\[].*[）)】\\]]$")) return false;
        int han = 0;
        for (int i = 0; i < t.length(); i++) { char c = t.charAt(i); if (c >= 0x4e00 && c <= 0x9fff) han++; }
        return han >= 6 && han * 10 >= t.length() * 5;
    }

    /** 清理 AI 解说里不该念出来的内容：字幕/文字/水印/弹幕/logo 引用、直接引语、书面提示词、半句残留等，保证配音自然完整。 */
    static String cleanAiNarration(String voice) {
        if (voice == null) return "";
        String s = voice.trim();
        // 统一引号，方便识别直接引语
        s = s.replace('“', '"').replace('”', '"').replace('「', '"').replace('」', '"').replace('『', '"').replace('』', '"')
             .replace("‘", "'").replace("’", "'");
        // 按小句切分，整句丢掉含字幕/水印/弹幕/引语等元信息的片段，避免删一半留下半句话
        String[] parts = s.split("(?<=[，。；！？,;!?])");
        StringBuilder sb = new StringBuilder();
        boolean inQuote = false;
        boolean droppedClause = false;
        for (String part : parts) {
            if (part == null) continue;
            String p = part.trim();
            if (p.isEmpty()) continue;
            // 1) 提到字幕/文字/水印/弹幕/logo/片名/广告的整个小句丢弃
            if (p.matches(".*(字幕|弹幕|水印|台标|logo|LOGO|片名|广告字样|文字显示|画面文字|屏幕文字|台词文字|字幕组).*")) { droppedClause = true; continue; }
            // 2) 冒号/引号直接引语，或“沉声道/朗声道/开口道/说道”引出的台词小句丢弃（避免照念字幕）
            int q = 0;
            for (int qi = 0; qi < p.length(); qi++) { char qc = p.charAt(qi); if (qc == '"' || qc == '\'') q++; }
            if (inQuote || q > 0) {
                if (q % 2 == 1) inQuote = !inQuote;
                droppedClause = true;
                continue;
            }
            if (p.matches(".*(沉声道|低声道|朗声道|冷声道|开口道|说道|喊道|问道|答道|宣布道|表示)[：:，,]?.*")) { droppedClause = true; continue; }
            // 3) 画外书面提示词丢弃
            if (p.matches(".*(画面中|画面里|镜头中|截图中|图中|我们来看看|我们可以看到).*")) { droppedClause = true; continue; }
            sb.append(p);
        }
        String out = sb.toString().trim();
        out = out.replaceAll("[，,]{2,}", "，").replaceAll("[，,、；;：:]+([。！？!?])", "$1")
                 .replaceAll("^[，,、；;：:\\s]+", "").replaceAll("[，,、；;：:\\s]+$", "").trim();
        // 去掉末尾半句残留（例如“其中一人低”“气氛凝重，他宣布”），最多回退两次
        for (int round = 0; round < 2; round++) {
            if (out.isEmpty()) break;
            String[] cl = out.split("(?<=[，。；！？,;!?])");
            if (cl.length <= 1) break;
            String last = cl[cl.length - 1].trim();
            String bare = last.replaceAll("[，。；！？,;!?\\s]+$", "");
            boolean dangling = bare.length() < 5
                    || bare.matches(".*(沉声道|低声道|朗声道|冷声道|开口道|说道|喊道|问道|答道|宣布|表示|仿佛|似乎|好像|其中一人|有人|众人|他|她|对方|气氛|正在|已经|将要|准备|像是|如同).{0,3}$");
            if (!dangling) break;
            StringBuilder t = new StringBuilder();
            for (int i = 0; i < cl.length - 1; i++) t.append(cl[i]);
            out = t.toString().trim().replaceAll("[，,、；;：:\\s]+$", "").trim();
        }
        if (out.isEmpty()) return "";
        // 删过引用/引语后如果只剩一个很短的半句（如“山门前。”“一个巨大的机械装置前。”），整段丢掉，避免别扭的残句
        if (droppedClause && out.length() < 16) return "";
        if (!out.matches(".*[。！？!?…]$")) out = out + "。";
        return out;
    }

    /** 智谱 GLM-4.5V/4.6V 默认开启思考会先输出大段 reasoning（拖慢、耗 token、易 429/截断），写解说时关闭思考，直接出 JSON。 */
    private static void applyThinkingOff(Settings st, JSONObject body, String model) {
        if (st == null || body == null || model == null) return;
        String base = st.aiBaseUrl == null ? "" : st.aiBaseUrl.trim();
        boolean zhipuHost = base.isEmpty() || base.contains("bigmodel.cn") || base.contains("z.ai");
        if (!zhipuHost) return;
        String m = model.toLowerCase();
        if (m.startsWith("glm-4.5v") || m.startsWith("glm-4.6v")) {
            try {
                JSONObject th = new JSONObject();
                th.put("type", "disabled");
                body.put("thinking", th);
            } catch (Exception ignored) {}
        }
    }

    private static String styleInstruction(String key) {
        if (STYLE_STORY.equals(key)) return "剧情解说：像抖音影视解说博主一样，把这段视频讲成一个完整、有因果、有悬念的故事：开场抓人，中间有解读、有情绪、有吐槽，结尾留悬念或观点，不要平铺直叙。";
        if (STYLE_FUNNY.equals(key)) return "搞笑吐槽风：轻松幽默地吐槽画面里好笑的细节，但不低俗、不编造。";
        if (STYLE_HYPE.equals(key)) return "热血燃向风：短句有节奏，突出画面里的高能、气势或快乐氛围。";
        if (STYLE_WARM.equals(key)) return "走心温情风：细腻温柔，写出画面里的情绪、陪伴、温暖或甜美感。";
        if (STYLE_SCIENCE.equals(key)) return "镜头拉片风：在讲清画面内容的同时，点出景别、光线、色彩、构图、运镜和剪辑节奏带来的情绪效果，有解读有观点，不要只报流水账。";
        return "爆款悬疑风：开头抓人，按画面推进讲清人物、动作和事件变化，结尾留回味。";
    }

    private static JSONObject parseJsonScript(String content) throws Exception {
        String s = content == null ? "" : content.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl >= 0) s = s.substring(nl + 1);
            int end = s.lastIndexOf("```");
            if (end >= 0) s = s.substring(0, end);
            s = s.trim();
        }
        // 1) 从回复里提取第一个括号配对的 JSON 对象（跳过解释文字/代码块）
        String candidate = extractFirstJsonObject(s);
        String[] tries = candidate == null ? new String[0] : new String[]{
                candidate,
                candidate.replaceAll(",\\s*([}\\]])", "$1"), // 去掉尾随逗号
                repairJson(candidate)
        };
        for (String t : tries) {
            try {
                JSONObject o = new JSONObject(t);
                if (o.optJSONArray("segments") != null) return o;
            } catch (Exception ignored) {}
        }
        // 2) 没有合法 JSON 时不再把模型的解释/计划/思考文字当解说词，直接报错交由上层做纯文本 JSON 修复
        throw new Exception("AI 返回格式异常（不是合法 JSON 或缺少 segments）");
    }

    /** 修复常见 JSON 小问题：去掉 BOM、把字符串内部未转义的换行/制表符替换为空格、去掉尾随逗号。 */
    private static String repairJson(String s) {
        if (s == null) return "";
        if (s.startsWith("\ufeff")) s = s.substring(1);
        StringBuilder sb = new StringBuilder();
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) { esc = false; sb.append(c); continue; }
                if (c == '\\') { esc = true; sb.append(c); continue; }
                if (c == '"') { inStr = false; sb.append(c); continue; }
                if (c == '\n' || c == '\r' || c == '\t') { sb.append(' '); continue; }
                sb.append(c);
            } else {
                if (c == '"') inStr = true;
                sb.append(c);
            }
        }
        return sb.toString().replaceAll(",\\s*([}\\]])", "$1");
    }

    /** 从任意文本中提取第一个 {} 配对的 JSON 对象（正确处理字符串内的括号与转义）。 */
    private static String extractFirstJsonObject(String s) {
        if (s == null) return null;
        for (int start = s.indexOf('{'); start >= 0; start = s.indexOf('{', start + 1)) {
            int depth = 0;
            boolean inStr = false, esc = false;
            for (int i = start; i < s.length(); i++) {
                char c = s.charAt(i);
                if (inStr) {
                    if (esc) esc = false;
                    else if (c == '\\') esc = true;
                    else if (c == '"') inStr = false;
                    continue;
                }
                if (c == '"') { inStr = true; continue; }
                if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return s.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String cleanTitle(String t) {
        if (t == null) return "";
        String s = t.trim();
        s = s.replaceAll("^[《「『“\"'【\\[]+", "").replaceAll("[》」』”\"'】\\]]+$", "");
        s = s.replace("\n", " ").trim();
        if (s.length() > 18) s = s.substring(0, 18);
        return s;
    }

    // ------------------------------------------------------------------ 原声文案直接成稿（带时间轴）

    /**
     * 当视频里识别到清晰原声时：解说词直接采用原声文案本身，不添加“先看原声 / 原声里说 / 注意这句台词”等任何串词，
     * 也不掺入本地模板句；每句保留它在原视频里的 startMs / endMs，供配音按原时间轴对齐。
     */
    public static JSONObject generateFromTranscript(List<SpeechExtractor.Segment> timed, String styleKey) throws Exception {
        if (timed == null || timed.isEmpty()) throw new Exception("没有识别到可用的视频原声文案");
        if (!STYLES.containsKey(styleKey)) styleKey = STYLE_SUSPENSE;
        StyleDef def = STYLES.get(styleKey);
        JSONArray segs = new JSONArray();
        StringBuilder full = new StringBuilder();
        StringBuilder display = new StringBuilder();
        int count = 0;
        for (int i = 0; i < timed.size(); i++) {
            SpeechExtractor.Segment sg = timed.get(i);
            if (sg == null) continue;
            String line = cleanVoice(sg.text);
            if (line.isEmpty()) continue;
            JSONObject so = new JSONObject();
            so.put("voice", line);
            so.put("screen", "视频原声");
            so.put("startMs", Math.max(0, sg.startMs));
            so.put("endMs", Math.max(sg.startMs + 300, sg.endMs));
            segs.put(so);
            if (display.length() > 0) display.append("\n");
            display.append(line);
            full.append(line);
            count++;
        }
        if (count == 0) throw new Exception("没有识别到可用的视频原声文案");

        String title = null;
        for (int i = 0; i < segs.length() && title == null; i++) {
            String h = stripEndPunct(segs.optJSONObject(i).optString("voice", ""));
            char last = h.length() > 0 ? h.charAt(h.length() - 1) : ' ';
            boolean dangling = "的了着过在把被让给和跟与对向从到为是有个张只他她它我你".indexOf(last) >= 0;
            boolean badStart = h.matches("^(嗯|啊|哦|呃|喂|你好|大家好|今天|然后|这个|那个|你|我|他|她).*");
            if (!dangling && !badStart && h.length() >= 5 && h.length() <= 14 && hasHan(h) && h.indexOf('《') < 0) {
                title = h;
            }
        }
        if (title == null || title.isEmpty()) title = def.titles[0];

        JSONObject out = new JSONObject();
        out.put("title", title);
        out.put("summary", "解说词自动取自视频原声台词，不添加串词与模板句，并按原时间轴同步 · 共 " + count + " 句 / " + full.length() + " 字");
        out.put("mood", styleMood(styleKey));
        JSONArray tags = new JSONArray();
        tags.put("#影视解说");
        tags.put("#" + styleName(styleKey));
        tags.put("#原声文案");
        out.put("tags", tags);
        out.put("segments", segs);
        out.put("script", display.toString());
        out.put("styleKey", styleKey);
        out.put("styleName", styleName(styleKey));
        out.put("hintUsed", 0);
        out.put("sourceUsed", count);
        out.put("sourceScript", full.toString());
        out.put("sourceChars", full.length());
        out.put("timed", true);
        out.put("targetSec", 0);
        out.put("charsPerSec", 0);
        return out;
    }

    // ------------------------------------------------------------------ 主入口

    public static JSONObject generate(VideoAnalyzer.Result an, int targetSeconds, String styleKey) throws Exception {
        return generate(an, targetSeconds, styleKey, "", "", 5.0f);
    }

    public static JSONObject generate(VideoAnalyzer.Result an, int targetSeconds, String styleKey,
                                      String hint, float charsPerSec) throws Exception {
        return generate(an, targetSeconds, styleKey, hint, "", charsPerSec);
    }

    /**
     * 根据分析结果 + 用户看点提示 + 视频原声识别文案生成解说词。
     * 返回 {title, summary, mood, tags:[], segments:[{voice, screen}], script, analysis,
     *       styleName, styleKey, hintUsed, sourceUsed, sourceScript, sourceChars, charsPerSec}
     *
     * @param hint         用户填写的本段看点 / 剧情提示，可为空
     * @param sourceScript 离线语音识别得到的视频原声台词，可为空
     * @param charsPerSec  实测配音语速（字/秒，含标点），用于精准控制文案长度
     */
    public static JSONObject generate(VideoAnalyzer.Result an, int targetSeconds, String styleKey,
                                      String hint, String sourceScript, float charsPerSec) throws Exception {
        return generate(an, targetSeconds, styleKey, hint, sourceScript, charsPerSec, 160);
    }

    public static JSONObject generate(VideoAnalyzer.Result an, int targetSeconds, String styleKey,
                                      String hint, String sourceScript, float charsPerSec, int gapMs) throws Exception {
        if (an == null || an.beats == null || an.beats.isEmpty()) throw new Exception("没有可用的画面分析结果");
        if (!STYLES.containsKey(styleKey)) styleKey = STYLE_SUSPENSE;
        StyleDef def = STYLES.get(styleKey);
        int n = an.beats.size();
        int totalTarget = targetChars(targetSeconds, styleKey, charsPerSec, gapMs);
        int per = Math.max(10, Math.round(totalTarget / (float) n));

        List<String> hintClauses = parseHint(hint);
        List<String> sourceClauses = parseSourceScript(sourceScript);
        String hookClause = "";
        boolean hookFromSource = false;
        String closingSourceClause = "";
        Map<Integer, List<String>> hintAt = new HashMap<>();
        Map<Integer, String> sourceAt = new HashMap<>();
        int bodySlots = Math.max(0, n - 2);

        // 1) 用户填写的看点提示优先：第一句做开场，其余均匀铺到正文
        if (!hintClauses.isEmpty()) {
            hookClause = hintClauses.get(0);
            List<String> rest = hintClauses.subList(1, hintClauses.size());
            if (bodySlots == 0) {
                StringBuilder hb = new StringBuilder(hookClause);
                for (String c : rest) {
                    if (hb.length() + c.length() + 1 <= 44) hb.append("，").append(c);
                }
                hookClause = hb.toString();
            } else {
                for (int j = 0; j < rest.size(); j++) {
                    int slot = 1 + (int) Math.floor((j + 0.5) * bodySlots / rest.size());
                    if (slot < 1) slot = 1;
                    if (slot > n - 2) slot = n - 2;
                    List<String> list = hintAt.get(slot);
                    if (list == null) { list = new ArrayList<>(); hintAt.put(slot, list); }
                    list.add(rest.get(j));
                }
            }
        }

        // 2) 视频原声台词：开场优先用第一句，其余穿插进正文和收尾，让解说围绕视频本身展开
        if (!sourceClauses.isEmpty()) {
            int srcStart = 0;
            if (hookClause.isEmpty()) {
                hookClause = sourceClauses.get(0);
                hookFromSource = true;
                srcStart = 1;
            }
            // 没有看点提示时，最后一句原声留给收尾，首尾都贴着视频内容
            int srcEnd = sourceClauses.size();
            if (hintClauses.isEmpty() && bodySlots > 0 && sourceClauses.size() - srcStart >= 2) {
                closingSourceClause = sourceClauses.get(sourceClauses.size() - 1);
                srcEnd = sourceClauses.size() - 1;
            }
            if (bodySlots > 0 && srcEnd > srcStart) {
                List<Integer> freeSlots = new ArrayList<>();
                for (int s = 1; s <= n - 2; s++) if (!hintAt.containsKey(s)) freeSlots.add(s);
                int restCount = srcEnd - srcStart;
                int maxUse = Math.min(restCount, (int) Math.floor(freeSlots.size() * 0.70f));
                for (int j = 0; j < maxUse; j++) {
                    int idx = (int) Math.floor((j + 0.5) * freeSlots.size() / maxUse);
                    if (idx < 0) idx = 0;
                    if (idx >= freeSlots.size()) idx = freeSlots.size() - 1;
                    sourceAt.put(freeSlots.get(idx), sourceClauses.get(srcStart + j));
                }
            } else if (bodySlots == 0) {
                // 极短片段（只有开场和收尾）：把更多原声内容并入开场
                StringBuilder hb = new StringBuilder();
                for (int k = srcStart; k < sourceClauses.size() && k < srcStart + 2; k++) {
                    if (hb.length() + sourceClauses.get(k).length() + 1 <= 42) {
                        if (hb.length() > 0) hb.append("，");
                        hb.append(sourceClauses.get(k));
                    }
                }
                if (hb.length() > 0 && hookClause.length() + hb.length() + 1 <= 48) {
                    hookClause = hookClause + "，" + hb;
                }
                closingSourceClause = "";
            }
        }

        // 用视频特征做随机种子：同一段视频同一风格结果稳定，换风格则完全不同
        long seed = 0x9E3779B9L ^ (an.durationMs * 31L) ^ (an.faceFrames * 131L) ^ (an.sceneCuts * 17L)
                ^ ((long) Math.round(an.avgBrightness * 1000) << 7) ^ styleKey.hashCode()
                ^ ((long) hintClauses.size() * 7919L) ^ ((long) sourceClauses.size() * 104729L);
        Random rnd = new Random(seed);
        Set<String> used = new HashSet<>();
        List<String> voices = new ArrayList<>();
        JSONArray segs = new JSONArray();
        String prevLine = "";
        String lastCat = "";

        for (int i = 0; i < n; i++) {
            VideoAnalyzer.Beat b = an.beats.get(i);
            String line = null;
            if (i == 0) {
                if (!hookClause.isEmpty()) {
                    line = composeHint(hookFromSource ? SRC_HOOK : def.hintHook, def.tails, hookClause, per, used, rnd);
                }
                if (line == null) {
                    line = pick(def.hook, per + 2, used, rnd, true);
                    if (line != null && line.length() < per - 4) line = appendTail(def, line, per, used, rnd);
                }
            } else if (i == n - 1) {
                if (!closingSourceClause.isEmpty()) {
                    line = composeHint(SRC_CLOSING, def.tails, closingSourceClause, per, used, rnd);
                }
                if (line == null) line = pick(def.closing, per + 4, used, rnd, true);
            } else {
                List<String> hc = hintAt.get(i);
                if (hc != null && !hc.isEmpty()) {
                    StringBuilder joined = new StringBuilder();
                    for (int k = 0; k < hc.size(); k++) {
                        if (k > 0) joined.append("，");
                        joined.append(hc.get(k));
                    }
                    String[] frames = b.highlight ? def.hintBodyHi : def.hintBody;
                    line = composeHint(frames, def.tails, joined.toString(), per, used, rnd);
                }
                if (line == null && sourceAt.containsKey(i)) {
                    String sc = sourceAt.get(i);
                    String[] frames = b.highlight ? SRC_BODY_HI : SRC_BODY;
                    line = composeHint(frames, def.tails, sc, per, used, rnd);
                }
                if (line == null) {
                    String cat = chooseCategory(b, an, lastCat);
                    String[] pool = def.pools.get(cat);
                    line = pick(pool, per, used, rnd, false);
                    if (line == null && isSceneCategory(cat)) {
                        // 场景句用完后，先在相关场景句池里轮换，而不是马上退回空泛的通用句
                        String[] alts = sceneAlternates(cat);
                        for (String alt : alts) {
                            if (line != null) break;
                            line = pick(def.pools.get(alt), per, used, rnd, false);
                        }
                        if (line == null) {
                            // 相关场景句也全用过了：只在当前画面确实具备的场景池里循环复用，避开上一句
                            String[] tries;
                            if (b.snow) tries = b.faces >= 2 ? new String[]{"snow", "sweet"} : new String[]{"snow"};
                            else if (isSweetBeat(b)) tries = new String[]{"sweet"};
                            else if (b.crowd && b.city) tries = new String[]{"citycrowd", "crowd", "city"};
                            else if (b.crowd) tries = new String[]{"crowd", "citycrowd"};
                            else if (b.city) tries = new String[]{"city", "citycrowd"};
                            else if (b.nature) tries = new String[]{"nature"};
                            else tries = new String[0];
                            for (String key : tries) {
                                String[] sp = def.pools.get(key);
                                if (sp == null || sp.length == 0) continue;
                                int start = rnd.nextInt(sp.length);
                                for (int k = 0; k < sp.length; k++) {
                                    String cand = sp[(start + k) % sp.length];
                                    if (!cand.equals(prevLine)) { line = cand; break; }
                                }
                                if (line != null) break;
                            }
                        }
                    }
                    if (line == null || line.equals(prevLine)) line = pick(def.generic(), per, used, rnd, false);
                    if (line == null) line = pick(pool, per, new HashSet<String>(), rnd, false);
                    lastCat = cat;
                    if (line == null) line = "画面继续推进，信息一点一点铺开。";
                    if (line.length() < per - 5) line = appendTail(def, line, per, used, rnd);
                }
            }
            if (line == null) line = "画面继续推进，信息一点一点铺开。";
            line = cleanVoice(line);
            voices.add(line);
            prevLine = line;

            JSONObject so = new JSONObject();
            so.put("voice", line);
            so.put("screen", describeBeat(b));
            segs.put(so);
        }

        StringBuilder all = new StringBuilder();
        for (int i = 0; i < voices.size(); i++) all.append(voices.get(i));

        String title = makeTitle(def, an, hintClauses, sourceClauses, rnd);
        JSONObject out = new JSONObject();
        out.put("title", title);
        StringBuilder prefix = new StringBuilder();
        if (!hintClauses.isEmpty()) prefix.append("已结合 ").append(hintClauses.size()).append(" 条看点提示");
        if (!sourceClauses.isEmpty()) {
            if (prefix.length() > 0) prefix.append(" · ");
            prefix.append("已识别原声 ").append(sourceScript == null ? 0 : sourceScript.length()).append(" 字并融入解说");
        }
        String summary = makeSummary(an);
        if (prefix.length() > 0) summary = prefix + " · " + summary;
        out.put("summary", summary);
        out.put("mood", styleMood(styleKey));
        JSONArray tags = new JSONArray();
        tags.put("#影视解说");
        tags.put("#" + styleName(styleKey));
        tags.put("#本地生成");
        out.put("tags", tags);
        out.put("segments", segs);
        out.put("script", all.toString());
        out.put("analysis", an.toJson());
        out.put("styleKey", styleKey);
        out.put("styleName", styleName(styleKey));
        out.put("hintUsed", hintClauses.size());
        out.put("sourceUsed", sourceAt.size() + (!closingSourceClause.isEmpty() ? 1 : 0) + (hookFromSource ? 1 : 0));
        out.put("sourceScript", sourceScript == null ? "" : sourceScript);
        out.put("sourceChars", sourceScript == null ? 0 : sourceScript.length());
        out.put("charsPerSec", Math.round(clampRate(charsPerSec) * 100f) / 100f);
        return out;
    }

    private static String composeHint(String[] frames, String[] tails, String clauses, int per, Set<String> used, Random rnd) {
        if (frames == null || frames.length == 0) return null;
        String body = stripEndPunct(clauses);
        if (body.isEmpty()) return null;
        // 用户句子本身已带转折/承接词时，不再硬加“接下来，/紧接着，”之类的前缀，避免读起来别扭
        boolean selfConnect = body.startsWith("最后") || body.startsWith("结果") || body.startsWith("然而")
                || body.startsWith("但是") || body.startsWith("可") || body.startsWith("紧接着")
                || body.startsWith("随后") || body.startsWith("于是") || body.startsWith("终于");
        String prefix = "";
        if (!selfConnect) {
            List<Integer> avail = new ArrayList<>();
            for (int i = 0; i < frames.length; i++) if (!used.contains(frames[i])) avail.add(i);
            if (avail.isEmpty()) {
                for (int i = 0; i < frames.length; i++) avail.add(i);
            }
            prefix = frames[avail.get(rnd.nextInt(avail.size()))];
            used.add(prefix);
        }
        String line = prefix + body + "。";
        // 看点句本身已经准确表达信息，只在明显偏短时补一句风格化短句撑满节奏
        if (line.length() < per - 7) {
            String tail = pickTailFrom(tails, per - line.length(), used, rnd, 6);
            if (tail != null) {
                used.add(tail);
                line = line + tail;
            }
        }
        return line;
    }

    /** 给偏短的模板句补一句同风格短句尾巴（只补一句，避免同一段里尾巴堆叠重复）。 */
    private static String appendTail(StyleDef def, String line, int per, Set<String> used, Random rnd) {
        if (def.tails == null || def.tails.length == 0) return line;
        int remain = per - line.length();
        if (remain < 4) return line;
        String tail = pickTailFrom(def.tails, remain, used, rnd, 5);
        if (tail == null) return line;
        used.add(tail);
        return line + tail;
    }

    private static boolean isSceneCategory(String cat) {
        return "citycrowd".equals(cat) || "crowd".equals(cat) || "city".equals(cat) || "nature".equals(cat)
                || "snow".equals(cat) || "sweet".equals(cat);
    }

    private static String[] sceneAlternates(String cat) {
        if ("citycrowd".equals(cat)) return new String[]{"crowd", "city"};
        if ("crowd".equals(cat)) return new String[]{"citycrowd", "city"};
        if ("city".equals(cat)) return new String[]{"citycrowd", "crowd"};
        if ("snow".equals(cat)) return new String[]{"generic"};
        if ("sweet".equals(cat)) return new String[]{"generic"};
        if ("nature".equals(cat)) return new String[]{"generic"};
        return new String[0];
    }

    /** 明亮、低能量、两人同框：更像温馨 / 甜宠互动，而不是对峙；用更贴合的画面句。 */
    private static boolean isSweetBeat(VideoAnalyzer.Beat b) {
        return b.faces >= 2 && !b.snow && !b.city && !b.crowd && b.brightness > 0.50f
                && b.motion < 0.58f && b.score < 0.70f;
    }

    private static String pickTailFrom(String[] tails, int remain, Set<String> used, Random rnd, int tolerance) {
        if (tails == null || tails.length == 0) return null;
        List<Integer> avail = new ArrayList<>();
        for (int i = 0; i < tails.length; i++) {
            if (used.contains(tails[i])) continue;
            int l = tails[i].length();
            if (l >= 4 && l <= remain + tolerance) avail.add(i);
        }
        if (avail.isEmpty()) {
            // 尾巴句用完后允许循环复用（优先复用最短、最贴合的），否则长视频后半段会明显偏短
            for (int i = 0; i < tails.length; i++) {
                int l = tails[i].length();
                if (l >= 4 && l <= remain + tolerance + 2) avail.add(i);
            }
        }
        if (avail.isEmpty()) {
            for (int i = 0; i < tails.length; i++) {
                int l = tails[i].length();
                if (l >= 4 && l <= remain + tolerance + 5) avail.add(i);
            }
        }
        if (avail.isEmpty()) return null;
        int best = avail.get(0);
        int bestDiff = Integer.MAX_VALUE;
        for (Integer idx : avail) {
            int diff = Math.abs(tails[idx].length() - remain);
            if (diff < bestDiff) { bestDiff = diff; best = idx; }
        }
        return tails[best];
    }

    private static String chooseCategory(VideoAnalyzer.Beat b, VideoAnalyzer.Result an, String lastCat) {
        String cat;
        // 先按可解释的场景标签选句：雪景 / 温馨双人 / 人海 / 城市高楼 / 城市+人海 / 自然草木，保证解说内容贴着画面
        if (b.snow) {
            cat = "snow";
        } else if (isSweetBeat(b)) {
            cat = "sweet";
        } else if (b.crowd && b.city) {
            cat = "citycrowd";
        } else if (b.crowd) {
            cat = "crowd";
        } else if (b.city) {
            cat = "city";
        } else if (b.nature) {
            cat = "nature";
        } else if (b.highlight) {
            cat = "highlight";
        } else if (b.cut) {
            cat = "cut";
        } else if (b.faces >= 2) {
            cat = "twoFaces";
        } else if (b.faces == 1) {
            cat = b.faceRatio > 0.07f ? "closeup" : "oneFace";
        } else {
            // 没有检测到清晰人脸：只描述画面与声音，不臆造人物
            if (an.hasAudio && b.audio > 0.72f) cat = "loud";
            else if (b.motion > 0.55f) cat = "fast";
            else if (b.brightness < 0.30f) cat = "dark";
            else if (b.brightness > 0.68f) cat = "bright";
            else if (b.colorfulness > 0.48f || Math.abs(b.warmth) > 0.28f) cat = "color";
            else if (b.motion < 0.26f) cat = "slow";
            else cat = "noFace";
        }
        if (cat.equals(lastCat) && !"highlight".equals(cat) && !isSceneCategory(cat)) {
            // 连续两段出现同一类非场景画面：优先用通用推进句，避免复读；
            // 场景类（雪景 / 城市 / 人海 / 温馨双人等）有多句可选，保持贴着画面继续讲
            if (!"generic".equals(lastCat)) return "generic";
        }
        return cat;
    }

    private static String pick(String[] pool, int targetLen, Set<String> used, Random rnd, boolean allowRepeatCooldown) {
        if (pool == null || pool.length == 0) return null;
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < pool.length; i++) if (!used.contains(pool[i])) candidates.add(i);
        if (candidates.isEmpty()) {
            if (!allowRepeatCooldown) return null;
            for (int i = 0; i < pool.length; i++) candidates.add(i);
        }
        // 在未使用的句子里优先挑长度最接近目标（±3 字内），否则挑长度最接近目标的那一句
        List<Integer> fit = new ArrayList<>();
        for (Integer idx : candidates) {
            int len = pool[idx].length();
            if (len >= targetLen - 4 && len <= targetLen + 7) fit.add(idx);
        }
        int idx;
        if (!fit.isEmpty()) {
            idx = fit.get(rnd.nextInt(fit.size()));
        } else {
            idx = candidates.get(0);
            int bestDiff = Integer.MAX_VALUE;
            for (Integer c : candidates) {
                int diff = Math.abs(pool[c].length() - targetLen);
                if (diff < bestDiff) { bestDiff = diff; idx = c; }
            }
        }
        String line = pool[idx];
        used.add(line);
        return line;
    }

    private static String makeTitle(StyleDef def, VideoAnalyzer.Result an, List<String> hintClauses,
                                    List<String> sourceClauses, Random rnd) {
        // 看点第一句足够精炼时，直接用它做标题，更贴合这支视频
        if (hintClauses != null && !hintClauses.isEmpty()) {
            String h = stripEndPunct(hintClauses.get(0));
            if (h.length() >= 4 && h.length() <= 16 && !h.startsWith("片段") && !h.startsWith("这段")
                    && !h.startsWith("主要") && !h.startsWith("讲述") && !h.startsWith("讲的")
                    && !h.startsWith("电影") && !h.startsWith("影片") && !h.startsWith("视频")
                    && !h.startsWith("最后") && !h.startsWith("然后") && !h.startsWith("结局")
                    && h.indexOf('《') < 0) {
                return h;
            }
        }
        // 没有填写看点时，若原声识别第一句足够简短，也直接拿来做标题（自动来自视频内容）
        if (sourceClauses != null && !sourceClauses.isEmpty()) {
            String h = stripEndPunct(sourceClauses.get(0));
            char last = h.length() > 0 ? h.charAt(h.length() - 1) : ' ';
            boolean dangling = "的了着过在把被让给和跟与对向从到为是有个张只他她它我你".indexOf(last) >= 0;
            if (!dangling && h.length() >= 5 && h.length() <= 12 && hasHan(h) && h.indexOf('《') < 0
                    && !h.matches("^(嗯|啊|哦|呃|喂|你好|大家好|今天|然后|这个|那个|你|我|他|她).*")) {
                return h;
            }
        }
        int maxFaces = 0;
        for (VideoAnalyzer.Beat b : an.beats) if (b.faces > maxFaces) maxFaces = b.faces;
        int idx = -1;
        if (an.highlights > 0) idx = 4;
        else if (maxFaces >= 2) idx = 2;
        else if (an.sceneCuts >= 3) idx = 3;
        else if (an.avgBrightness < 0.36f) idx = 1;
        if (idx < 0) idx = rnd.nextBoolean() ? 0 : 5;
        String t = def.titles[Math.max(0, Math.min(def.titles.length - 1, idx))];
        if (t.length() > 18) t = t.substring(0, 18);
        return t;
    }

    private static String makeSummary(VideoAnalyzer.Result an) {
        StringBuilder sb = new StringBuilder();
        sb.append("本地画面分析：抽检 ").append(an.sampleFrames).append(" 帧");
        if (an.faceFrames > 0) sb.append("，人物出镜 ").append(an.faceFrames).append(" 帧");
        sb.append("，场景切换 ").append(an.sceneCuts).append(" 处");
        if (an.highlights > 0) {
            sb.append("，高能点 ");
            for (int i = 0; i < an.highlightTimesMs.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(fmtTime(an.highlightTimesMs.get(i)));
            }
        } else {
            sb.append("，节奏整体平稳");
        }
        return sb.toString();
    }

    public static String fmtTime(long ms) {
        long s = Math.max(0, Math.round(ms / 1000.0));
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    private static String describeBeat(VideoAnalyzer.Beat b) {
        StringBuilder sb = new StringBuilder();
        if (b.snow) sb.append("雪景冬日");
        else if (isSweetBeat(b)) sb.append("双人互动 · 温馨");
        else if (b.crowd && b.city) sb.append("城市高楼 · 人海");
        else if (b.crowd) sb.append("人海人群");
        else if (b.city) sb.append("城市高楼");
        else if (b.nature) sb.append("自然草木");
        else if (b.faces >= 2) sb.append("双人同框");
        else if (b.faces == 1) sb.append(b.faceRatio > 0.07f ? "人物特写" : "人物出镜");
        else sb.append("环境镜头");
        if (b.cut) sb.append(" · 场景切换");
        if (b.highlight) sb.append(" · 高能");
        if (b.brightness < 0.30f) sb.append(" · 暗调");
        else if (b.brightness > 0.68f) sb.append(" · 亮调");
        if (b.motion > 0.55f) sb.append(" · 快节奏");
        if (b.audio > 0.70f) sb.append(" · 强配乐");
        return sb.toString();
    }

    private static String cleanVoice(String v) {
        if (v == null) return "";
        String t = v.trim();
        t = t.replaceAll("^\\s*(解说词?|旁白|文案|voice)\\s*[:：]\\s*", "");
        t = t.replace("*", "").replace("#", "").replace("`", "");
        t = t.replaceAll("\\s*\\n\\s*", "");
        return t.trim();
    }
}
