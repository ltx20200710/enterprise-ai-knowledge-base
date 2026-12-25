package com.ltx.rag.common;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 查询预处理（RAG 质量 R1/R2/R8）：在 bigram 分词前做归一化与扩展，解决口语/同义/错别字/
 * 中文数字/繁体问法召回不到制度原文的问题。
 *
 * <ul>
 *   <li>归一化 normalize()：繁简常用字转换、全角转半角、中文数字转阿拉伯数字
 *       （五十万→50万、十年→10年、五年→5年、一点五→1.5）。索引文本与查询共用同一归一化，
 *       保证两侧口径一致（如文档里的「三家供应商」与查询「3家」可互相命中）。</li>
 *   <li>停用词过滤：怎么/什么/多少/咋/呢/吗 等疑问词 bigram 不参与召回与覆盖率计算，
 *       避免稀释相关度、抬高无关文档分数。</li>
 *   <li>同义词/口语/错别字扩展：触发词命中时把制度原文用词以 0.5 降权加入查询 token，
 *       原词权重 1.0 不变；扩展只帮召回，不主导排序。</li>
 * </ul>
 */
public final class QueryPreprocessor {
    private QueryPreprocessor() {}

    /** 预处理结果：归一化文本、带权查询 token（原词 1.0 / 扩展词 0.5）、原词 token 集。 */
    public record Prepared(String normalized, Map<String, Double> tokenWeights, Set<String> baseTokens) {}

    public static final double EXPANSION_WEIGHT = 0.5;

    /** 疑问/语气停用 bigram 与单字：只过滤查询侧，索引侧保留（BM25 的 IDF 自会降权）。 */
    private static final Set<String> STOP_TOKENS = Set.of(
            "怎么", "什么", "多少", "如何", "怎样", "请问", "咋办", "么办", "是什", "么样",
            "哪些", "哪个", "哪里", "为什", "有多", "是多", "么呢", "了呢", "了么", "一下", "时候", "今天", "明天", "昨天", "公司",
            "呢", "吗", "吧", "啊", "呀", "哦", "嘛", "咋", "么", "什");
    /** 含这些字的 bigram 基本是疑问结构残片（如「假有」「少天」中的疑问字），一并过滤。 */
    private static final String STOP_CHARS = "怎咋呢吗吧啊呀哦嘛啥";

    /**
     * 同义词/口语/错别字扩展词典：触发词 → 制度原文用词（结合种子文档词表设计）。
     * 触发词在归一化查询中出现即扩展；扩展词分词后以 {@link #EXPANSION_WEIGHT} 降权参与召回。
     */
    private static final Map<String, List<String>> SYNONYMS = new LinkedHashMap<>();
    static {
        // 休假/请假/考勤
        SYNONYMS.put("休假", List.of("年假", "请假"));
        SYNONYMS.put("能休", List.of("年假", "享有"));
        SYNONYMS.put("休几天", List.of("年假", "天"));
        SYNONYMS.put("干满", List.of("入职满", "工龄"));
        SYNONYMS.put("工龄", List.of("入职满", "年假"));
        SYNONYMS.put("请假", List.of("年假", "病假", "事假"));
        SYNONYMS.put("年加", List.of("年假"));           // 错别字
        SYNONYMS.put("请加", List.of("请假"));
        SYNONYMS.put("考情", List.of("考勤"));
        SYNONYMS.put("打卡", List.of("考勤"));
        SYNONYMS.put("忘打卡", List.of("忘记打卡", "补卡"));
        SYNONYMS.put("忘记打卡", List.of("补卡"));
        SYNONYMS.put("打款", List.of("付款"));
        SYNONYMS.put("迟到", List.of("豁免", "扣减绩效"));
        SYNONYMS.put("没休完", List.of("顺延", "作废", "不折现"));
        SYNONYMS.put("折现", List.of("不折现", "作废"));
        SYNONYMS.put("加班费", List.of("加班", "调休"));
        // 薪酬
        SYNONYMS.put("工资", List.of("薪酬", "基本工资"));
        SYNONYMS.put("发工资", List.of("薪酬发放", "基本工资发放"));
        SYNONYMS.put("发薪", List.of("薪酬发放"));
        SYNONYMS.put("薪水", List.of("薪酬"));
        SYNONYMS.put("薪筹", List.of("薪酬"));           // 错别字
        SYNONYMS.put("奖金", List.of("绩效奖金", "年终奖"));
        SYNONYMS.put("辞职", List.of("离职", "解除劳动合同"));
        SYNONYMS.put("升职", List.of("晋升", "职级"));
        SYNONYMS.put("升一级", List.of("晋升", "职级"));
        SYNONYMS.put("晋生", List.of("晋升"));           // 错别字
        SYNONYMS.put("培训费", List.of("外部培训预算"));
        // 报销/出差
        SYNONYMS.put("酒店", List.of("住宿", "住宿标准"));
        SYNONYMS.put("最多", List.of("上限", "不超过"));
        SYNONYMS.put("多少钱", List.of("标准", "上限"));
        SYNONYMS.put("给报", List.of("报销", "住宿标准"));
        SYNONYMS.put("报多少", List.of("报销", "标准", "上限"));
        SYNONYMS.put("一晚", List.of("每晚", "住宿"));
        SYNONYMS.put("住属", List.of("住宿"));           // 错别字
        SYNONYMS.put("报消", List.of("报销"));           // 错别字
        SYNONYMS.put("报效", List.of("报销"));
        SYNONYMS.put("机票", List.of("飞机经济舱", "交通费"));
        SYNONYMS.put("火车", List.of("高铁二等座", "交通费"));
        SYNONYMS.put("餐补", List.of("餐费补贴"));
        SYNONYMS.put("吃饭补贴", List.of("餐费补贴"));
        SYNONYMS.put("请客户吃饭", List.of("业务招待", "人均"));
        SYNONYMS.put("招待客户", List.of("业务招待"));
        // 财务
        SYNONYMS.put("预蒜", List.of("预算"));           // 错别字
        SYNONYMS.put("采构", List.of("采购"));
        SYNONYMS.put("供应商", List.of("比价", "报价"));
        // IT
        SYNONYMS.put("电脑坏", List.of("设备维修", "备用机", "IT工单"));
        SYNONYMS.put("笔记本坏", List.of("设备维修", "备用机"));
        SYNONYMS.put("借电脑", List.of("备用机借用"));
        SYNONYMS.put("连不上网", List.of("VPN连接", "故障排查"));
        SYNONYMS.put("上不了网", List.of("VPN连接", "故障排查"));
        SYNONYMS.put("远程", List.of("VPN", "远程办公"));
        SYNONYMS.put("密码忘", List.of("重置密码", "账号锁定"));
        SYNONYMS.put("忘密码", List.of("重置密码"));
        SYNONYMS.put("账号锁", List.of("锁定", "解锁"));
        SYNONYMS.put("钓鱼邮件", List.of("钓鱼", "核实发件人"));
        SYNONYMS.put("装软件", List.of("软件中心", "正版软件"));
        SYNONYMS.put("U盘", List.of("移动存储介质", "杀毒扫描"));
        // 入职/行政
        SYNONYMS.put("入职材料", List.of("报到", "身份证", "离职证明"));
        SYNONYMS.put("订会议室", List.of("会议室预订"));
        SYNONYMS.put("会意室", List.of("会议室"));       // 错别字
        SYNONYMS.put("文具", List.of("办公用品", "申领"));
        SYNONYMS.put("空调坏", List.of("行政服务热线", "报修"));
        SYNONYMS.put("总部", List.of("总部位于", "上海"));
        // 产品
        SYNONYMS.put("上线", List.of("发布", "灰度"));
        SYNONYMS.put("多少钱一年", List.of("定价", "标准版", "专业版"));
        SYNONYMS.put("咋办", List.of("处理"));
    }

    /** 繁简常用字小表（「繁简」成对书写，只收企业制度/日常问答高频字，不做全量转换）。 */
    private static final Map<Character, Character> TRAD_TO_SIMP = new HashMap<>();
    static {
        String pairs = "報报 銷销 麼么 麽么 這这 們们 辦办 證证 帳账 賬账 錢钱 員员 門门 問问 題题 時时 間间 會会 議议 場场 預预 訂订 機机 關关 開开 閉闭 網网 絡络 連连 遠远 廠厂 廣广 東东 車车 馬马 龍龙 + "
                + "書书 記记 錄录 審审 準准 備备 復复 雜杂 單单 據据 憑凭 發发 髮发 達达 違违 規规 則则 條条 項项 類类 別别 權权 歷历 經经 濟济 務务 勞劳 動动 產产 業业 術术 師师 醫医 藥药 險险 養养 + "
                + "離离 職职 辭辞 資资 額额 採采 購购 價价 數数 統统 計计 請请 遲迟 曠旷 補补 簽签 嚴严 肅肃 處处 罰罚 獎奖 績绩 訓训 練练 晉晋 級级 評评 測测 試试 驗验 讓让 給给 還还 進进 過过 運运 + "
                + "輸输 選选 擇择 應应 當当 該该 須须 僅仅 個个 為为 與与 於于 從从 來来 對对 國国 裡里 裏里 後后 點点 鐘钟 萬万 億亿 兩两 幾几 歲岁 週周 曆历 號号 碼码 戶户 稅税 費费 貼贴 飲饮 館馆 + "
                + "廳厅 樓楼 層层 電电 腦脑 話话 說说 讀读 寫写 聽听 見见 視视 頻频 圖图 標标 確确 認认 識识 訊讯 軟软 體体 頁页 檔档 夾夹";
        for (String p : pairs.split(" ")) {
            if (p.length() == 2) TRAD_TO_SIMP.put(p.charAt(0), p.charAt(1));
        }
    }

    /** 归一化：繁简、全角、中文数字。索引与查询共用。 */
    public static String normalize(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '！' && c <= '～') c = (char) (c - 0xFEE0);       // 全角 ASCII 转半角
            else if (c == '　') c = ' ';
            Character simp = TRAD_TO_SIMP.get(c);
            sb.append(simp != null ? simp : c);
        }
        return convertChineseNumerals(sb.toString());
    }

    /** 查询预处理：归一化 → 分词 → 停用词过滤 → 同义词降权扩展。 */
    public static Prepared prepare(String query) {
        String normalized = normalize(query == null ? "" : query);
        Set<String> base = new LinkedHashSet<>();
        for (String t : TextTokenizer.tokenize(normalized)) {
            if (!isStopToken(t)) base.add(t);
        }
        Map<String, Double> weights = new LinkedHashMap<>();
        for (String t : base) weights.put(t, 1.0);
        for (Map.Entry<String, List<String>> e : SYNONYMS.entrySet()) {
            if (!normalized.contains(e.getKey())) continue;
            for (String expansion : e.getValue()) {
                for (String t : TextTokenizer.tokenize(normalize(expansion))) {
                    if (!isStopToken(t)) weights.merge(t, EXPANSION_WEIGHT, Math::max);
                }
            }
        }
        return new Prepared(normalized, weights, base);
    }

    /** 内容 token 集（多轮改写取关键词、话题切换检测用）：归一化+分词+停用词过滤，不扩展。 */
    public static Set<String> contentTokens(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : TextTokenizer.tokenize(normalize(text == null ? "" : text))) {
            if (!isStopToken(t)) out.add(t);
        }
        return out;
    }

    static boolean isStopToken(String token) {
        if (STOP_TOKENS.contains(token)) return true;
        for (int i = 0; i < token.length(); i++) {
            if (STOP_CHARS.indexOf(token.charAt(i)) >= 0) return true;
        }
        return false;
    }

    // ---------- 中文数字归一化 ----------

    private static final Map<Character, Integer> DIGITS = Map.ofEntries(
            Map.entry('零', 0), Map.entry('一', 1), Map.entry('二', 2), Map.entry('两', 2),
            Map.entry('三', 3), Map.entry('四', 4), Map.entry('五', 5), Map.entry('六', 6),
            Map.entry('七', 7), Map.entry('八', 8), Map.entry('九', 9));
    private static final Map<Character, Integer> SMALL_UNITS = Map.of('十', 10, '百', 100, '千', 1000);
    /** 单个数字字后跟这些量词才转换（五年→5年、两次→2次），避免「一线城市/一般」被误转。 */
    private static final String SINGLE_DIGIT_UNITS = "年月日天次元个倍分级档人家层楼号位名条项种类";

    /**
     * 中文数字串转阿拉伯数字：五十万→50万（保留万/亿后缀与制度原文「50 万元」口径一致）、
     * 十年→10年、三千→3000、一点五→1.5。无法确信是数字的串（如「万一」「一线」）原样保留。
     */
    static String convertChineseNumerals(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (!isNumeralChar(c)) { out.append(c); i++; continue; }
            int j = i;
            while (j < text.length() && isNumeralChar(text.charAt(j))) j++;
            String run = text.substring(i, j);
            // 一点五 → 1.5（数字+点+数字）
            if (run.length() == 1 && DIGITS.containsKey(c) && j + 1 < text.length()
                    && text.charAt(j) == '点' && DIGITS.containsKey(text.charAt(j + 1))) {
                out.append(DIGITS.get(c)).append('.').append(DIGITS.get(text.charAt(j + 1)));
                i = j + 2;
                continue;
            }
            String converted = convertRun(run, j < text.length() ? text.charAt(j) : '\0');
            out.append(converted != null ? converted : run);
            i = j;
        }
        return out.toString();
    }

    private static boolean isNumeralChar(char c) {
        return DIGITS.containsKey(c) || SMALL_UNITS.containsKey(c) || c == '万' || c == '亿';
    }

    /** 转换一段连续中文数字串；不确信时返回 null 表示保留原文。 */
    private static String convertRun(String run, char next) {
        if (run.length() == 1) {
            char c = run.charAt(0);
            if (DIGITS.containsKey(c) && SINGLE_DIGIT_UNITS.indexOf(next) >= 0) {
                return String.valueOf(DIGITS.get(c));
            }
            if (c == '十' && SINGLE_DIGIT_UNITS.indexOf(next) >= 0) return "10"; // 十年→10年
            return null; // 单个「十/万」或「一线」等不转
        }
        // 保留万/亿后缀：五十万 → 50万；一百万 → 100万
        char last = run.charAt(run.length() - 1);
        if (last == '万' || last == '亿') {
            Long head = parseChineseNumber(run.substring(0, run.length() - 1));
            return head == null ? null : head + String.valueOf(last);
        }
        if (run.indexOf('万') >= 0 || run.indexOf('亿') >= 0) {
            Long v = parseChineseNumber(run);
            return v == null ? null : String.valueOf(v);
        }
        Long v = parseChineseNumber(run);
        return v == null ? null : String.valueOf(v);
    }

    /** 解析不带万/亿后缀或带内部万/亿的中文数字；结构不合法返回 null。 */
    private static Long parseChineseNumber(String s) {
        if (s.isEmpty()) return null;
        long total = 0;      // 万/亿以上部分累计
        long section = 0;    // 当前小节（千百十个）
        int pendingDigit = -1;
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (DIGITS.containsKey(c)) {
                if (pendingDigit > 0) return null; // 「五三」这类非数字串
                pendingDigit = DIGITS.get(c);
                any = true;
            } else if (SMALL_UNITS.containsKey(c)) {
                int unit = SMALL_UNITS.get(c);
                int d = pendingDigit < 0 ? 1 : pendingDigit; // 十五→15、十→10
                if (pendingDigit == 0) return null;
                section += (long) d * unit;
                pendingDigit = -1;
                any = true;
            } else if (c == '万' || c == '亿') {
                long base = section + Math.max(pendingDigit, 0);
                if (base == 0) return null; // 「万一」不转
                total += base * (c == '万' ? 10_000L : 100_000_000L);
                section = 0;
                pendingDigit = -1;
                any = true;
            } else {
                return null;
            }
        }
        if (!any) return null;
        return total + section + Math.max(pendingDigit, 0);
    }
}
