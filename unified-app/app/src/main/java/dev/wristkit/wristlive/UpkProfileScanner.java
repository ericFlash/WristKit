package dev.wristkit.wristlive;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * ums 官方卡包（upk）运行时扫描建档。
 *
 * <p>流体云每张卡都有 upk 渲染模板（pages 槽位绑定 + config.json 身份），模板
 * 就是字段级对齐的官方语义。模板文件存放在 ums 私有目录，版本更新会以新文件
 * 落盘（hash_时间戳.upk）——所以档案不做编译期写死，改为运行时 root 扫描：
 * 指纹（文件清单）变化即重扫，模板更新自动跟上，新增卡自动入册。
 *
 * <p>槽位语义全部走<b>通用规则</b>而非字段白名单：ULE 模板的槽位词汇是平台约定
 * （value/percent 属性 + compact/expanded/middleCard/fluid 区域），所有卡共用。
 * 候选序 = 区域权重 × 词性权重，任何一张新卡无需手写一行档案。
 */
public final class UpkProfileScanner {
    private static final String TAG = "FitUpkScan";
    /**
     * ums 卡包目录候选路径：同一物理目录的不同挂载视图。app 进程发起的 su
     * （KernelSU 继承 app mount namespace）与 adb shell 的 su 视图可能不同——
     * 实测 /data/user/0 形态在 app 环境报 ENOENT，逐个探测取第一个可用者。
     */
    private static final String[] STORE_CANDIDATES = {
            "/data/user/0/com.oplus.pantanal.ums/files/store",
            "/data/data/com.oplus.pantanal.ums/files/store",
            // app 进程发起的 su 继承 app 的 mount namespace，ColorOS 把其它应用
            // 的数据目录从该视图摘除（ENOENT）。/proc/1/root 是 init 的全局
            // namespace root，穿透视图差异直达真实路径。
            "/proc/1/root/data/user/0/com.oplus.pantanal.ums/files/store",
    };
    private static final String PREFS = "wristkit_upk";
    private static final String KEY_PROFILES = "profiles";
    private static final String KEY_FINGERPRINT = "fingerprint";
    private static final String KEY_SCANNED_AT = "scannedAt";
    private static final String KEY_STORE_DIR = "storeDir";
    /** 扫描节流：文件指纹未变时至少间隔 6 小时。 */
    private static final long RESCAN_INTERVAL = 6L * 3600_000L;
    /** 单次 su 脚本的输出分段标记（纯文本头，upk 二进制之前）。 */
    private static final String HEADER_STORE = "@@@WKSTORE:";
    private static final String HEADER_FP = "@@@WKFP:";
    private static final String HEADER_SKIP = "@@@WKSKIP";
    private static final String HEADER_UPKS = "@@@WKUPKS";

    /** 槽位绑定：attr（value/percent/shown/src）= {{field}}。 */
    private static final Pattern BIND = Pattern.compile(
            "\"(value|percent|shown|src|current|progress)\"\\s*:\\s*\"\\{\\{([^}]+)\\}\\}\"");
    /** 区域键：绑定位置之前最近的 "region":{ 即该槽所属卡片区域。 */
    private static final Pattern REGION = Pattern.compile("\"([A-Za-z0-9_]+)\"\\s*:\\s*\\{");

    private UpkProfileScanner() {
    }

    /** 指纹未变且未过节流间隔则跳过；否则 root 拉取 store 全量重扫。 */
    public static synchronized void scanIfNeeded(Context context) {
        try {
            Log.i(TAG, "scanIfNeeded enter");
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long last = prefs.getLong(KEY_SCANNED_AT, 0L);
            String saved = prefs.getString(KEY_FINGERPRINT, null);
            // 只把格式合法的历史指纹传给脚本比较；非法/缺失按“必须重扫”处理。
            String savedFp = saved != null && saved.matches("[0-9a-f]{32}") ? saved : "";
            boolean due = savedFp.isEmpty()
                    || System.currentTimeMillis() - last >= RESCAN_INTERVAL;
            Probe probe = probe(prefs.getString(KEY_STORE_DIR, null), savedFp, due);
            if (probe.storeDir == null) {
                Log.i(TAG, "no reachable store dir (root denied or namespace blocked)");
                return;
            }
            if (!probe.storeDir.equals(prefs.getString(KEY_STORE_DIR, null))) {
                prefs.edit().putString(KEY_STORE_DIR, probe.storeDir).apply();
            }
            if (probe.skipped) {
                Log.i(TAG, "fingerprint unchanged ("
                        + probe.fingerprint.substring(0, Math.min(8, probe.fingerprint.length()))
                        + "), skip rebuild");
                return;
            }
            if (probe.profiles == null) return;
            android.content.SharedPreferences.Editor editor = prefs.edit()
                    .putString(KEY_PROFILES, probe.profiles)
                    .putLong(KEY_SCANNED_AT, System.currentTimeMillis());
            if (!probe.fingerprint.isEmpty()) {
                editor.putString(KEY_FINGERPRINT, probe.fingerprint);
            }
            editor.apply();
            Log.i(TAG, "profiles rebuilt fingerprint="
                    + probe.fingerprint.substring(0, Math.min(8, probe.fingerprint.length()))
                    + " cards=" + probe.cards);
        } catch (Throwable error) {
            Log.w(TAG, "scan failed", error);
        }
    }

    /** 一次 su 调用的结果：命中目录、清单指纹、是否跳过、以及变化时重建的档案。 */
    private static final class Probe {
        String storeDir;
        String fingerprint = "";
        boolean skipped;
        String profiles;
        int cards;
    }

    /** 当前档案 JSON（无则 null）。 */
    public static String profiles(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_PROFILES, null);
        } catch (RuntimeException error) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 存储

    private static final String MARK = "@@@UPKFILE:";

    /**
     * 一次 su 调用完成整条扫描链路：按缓存目录优先探测可用 store、算文件清单
     * 指纹；只有指纹变化或节流到期时，才在同一个 shell 脚本里继续
     * {@code find+cat} 拉取全部 upk。原来「逐个候选目录 ls」+「ls -l 取指纹」
     * +「全量拉取」要起多次 su 进程，现在稳定路径（未变化）只起 1 次。
     * 不用 tar：su 环境里 tar 的目录递归行为不可靠（实测目录内 upk 丢失）。
     */
    private static Probe probe(String cachedDir, String savedFp, boolean due) {
        Probe result = new Probe();
        Process process = null;
        try {
            String script = buildProbeScript(cachedDir, savedFp, due);
            process = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true).start();
            byte[] all = readAllBytes(process.getInputStream());
            process.waitFor();
            java.nio.charset.Charset utf8 = java.nio.charset.StandardCharsets.UTF_8;
            byte[] storeMark = HEADER_STORE.getBytes(utf8);
            int storeAt = indexOf(all, storeMark, 0);
            if (storeAt < 0) {
                String raw = new String(all, utf8).trim();
                Log.w(TAG, "su probe exit=" + process.exitValue() + " out="
                        + raw.substring(0, Math.min(raw.length(), 160)));
                return result;
            }
            int storeEnd = lineEnd(all, storeAt);
            result.storeDir = new String(all, storeAt + storeMark.length,
                    storeEnd - storeAt - storeMark.length, utf8).trim();
            if (result.storeDir.isEmpty()) {
                result.storeDir = null;
                return result;
            }
            int pos = storeEnd < all.length ? storeEnd + 1 : all.length;
            byte[] fpMark = HEADER_FP.getBytes(utf8);
            if (!startsWith(all, pos, fpMark)) {
                Log.w(TAG, "unexpected su probe header");
                return result;
            }
            int fpEnd = lineEnd(all, pos);
            String fp = new String(all, pos + fpMark.length, fpEnd - pos - fpMark.length, utf8).trim();
            if (fp.matches("[0-9a-f]{32}")) result.fingerprint = fp;
            pos = fpEnd < all.length ? fpEnd + 1 : all.length;
            if (startsWith(all, pos, HEADER_SKIP.getBytes(utf8))) {
                result.skipped = true;
                return result;
            }
            if (!startsWith(all, pos, HEADER_UPKS.getBytes(utf8))) {
                Log.w(TAG, "unexpected su probe section");
                return result;
            }
            int dataStart = lineEnd(all, pos);
            if (dataStart < all.length) dataStart++;

            Map<String, String[]> profiles = new TreeMap<>();
            Map<String, String> identity = new TreeMap<>();
            int total = 0;
            int cursor = dataStart;
            byte[] markBytes = MARK.getBytes(utf8);
            while (cursor < all.length - markBytes.length) {
                int hit = indexOf(all, markBytes, cursor);
                if (hit < 0) break;
                int nameStart = hit + markBytes.length;
                int lineEnd = nameStart;
                while (lineEnd < all.length && all[lineEnd] != '\n') lineEnd++;
                int contentStart = lineEnd + 1;
                if (contentStart > all.length) break;
                int next = indexOf(all, markBytes, contentStart);
                int contentEnd = next < 0 ? all.length : next;
                byte[] upk = java.util.Arrays.copyOfRange(all, contentStart, contentEnd);
                parseUpk(upk, profiles, identity);
                total++;
                cursor = contentEnd;
            }
            Log.i(TAG, "upk fetched=" + total + " parsed ok=" + profiles.size()
                    + " exit=" + process.exitValue());
            JSONObject root = new JSONObject();
            for (String sid : profiles.keySet()) {
                String[] p = profiles.get(sid);
                JSONObject card = new JSONObject();
                String name = identity.get(sid);
                if (name != null && !name.isEmpty()) card.put("n", name);
                card.put("t", p[0]);
                card.put("b", p[1]);
                card.put("p", p[2]);
                root.put(sid, card);
            }
            result.cards = profiles.size();
            Log.i(TAG, "scanned cards=" + profiles.size() + " fp="
                    + result.fingerprint.substring(0, Math.min(8, result.fingerprint.length())));
            if (!profiles.isEmpty()) result.profiles = root.toString();
            return result;
        } catch (Throwable error) {
            Log.w(TAG, "scan failed: " + error);
            return result;
        } finally {
            if (process != null) process.destroy();
        }
    }

    /**
     * 拼单次 su 脚本：
     * 1) 按「上次命中目录优先，其余候选兜底」依次 {@code ls -l}，第一个非空者胜出；
     * 2) 用 md5sum 算清单指纹（失败时 fp 为空，退化为每次都全量重扫，仍只需一次 su）；
     * 3) 指纹等于 savedFp 且未到节流期 → 输出 SKIP 直接结束；
     * 4) 否则 find 枚举 + cat 逐个输出（@@@UPKFILE: 分隔），由 Java 解析。
     */
    private static String buildProbeScript(String cachedDir, String savedFp, boolean due) {
        List<String> dirs = new ArrayList<>();
        if (cachedDir != null) {
            for (String candidate : STORE_CANDIDATES) {
                if (candidate.equals(cachedDir)) {
                    dirs.add(candidate);
                    break;
                }
            }
        }
        for (String candidate : STORE_CANDIDATES) {
            if (!dirs.contains(candidate)) dirs.add(candidate);
        }
        StringBuilder sh = new StringBuilder();
        sh.append("store=''");
        sh.append("; for d in");
        for (String d : dirs) sh.append(' ').append(shellQuote(d));
        sh.append("; do list=$(ls -l \"$d\" 2>/dev/null);");
        sh.append(" if [ -n \"$list\" ]; then store=\"$d\"; break; fi; done");
        sh.append("; if [ -z \"$store\" ]; then echo '").append(HEADER_STORE).append("'; exit 0; fi");
        sh.append("; echo \"").append(HEADER_STORE).append("$store\"");
        sh.append("; fp=$(printf '%s\\n' \"$list\" | md5sum 2>/dev/null | cut -d' ' -f1)");
        sh.append("; echo \"").append(HEADER_FP).append("$fp\"");
        sh.append("; if [ \"$fp\" = '").append(savedFp).append("' ] && [ '")
                .append(due ? "1" : "0").append("' = '0' ]; then echo '")
                .append(HEADER_SKIP).append("'; exit 0; fi");
        sh.append("; echo '").append(HEADER_UPKS).append("'");
        sh.append("; { cd \"$store\" && find . -type f -name '*.upk' 2>/dev/null | sort");
        sh.append(" | while read f; do echo \"").append(MARK).append("$f\"; cat \"$f\" 2>/dev/null; done; } 2>/dev/null");
        return sh.toString();
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static int lineEnd(byte[] data, int from) {
        int i = from;
        while (i < data.length && data[i] != '\n') i++;
        return i;
    }

    private static boolean startsWith(byte[] data, int offset, byte[] prefix) {
        if (offset < 0 || offset + prefix.length > data.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[offset + i] != prefix[i]) return false;
        }
        return true;
    }

    private static byte[] readAllBytes(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[65536];
        while (true) {
            int n = in.read(buffer);
            if (n < 0) break;
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    /** 简单字节子序列查找。 */
    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = from; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** 流式解 tar（512 字节头 + 数据），返回全部普通文件内容。 */
    private static List<byte[]> tarEntries(InputStream in) throws Exception {
        List<byte[]> files = new ArrayList<>();
        int entries = 0;
        byte[] header = new byte[512];
        while (true) {
            if (!readFully(in, header, 0)) {
                Log.w(TAG, "tar stream ended mid-header at entry " + entries);
                break;
            }
            String name = cstr(header, 0, 100);
            if (name.isEmpty()) break; // 双零块 = 结束
            entries++;
            long size = octal(header, 124, 12);
            int type = header[156] & 0xFF;
            boolean normal = type == 0 || type == '0';
            if (!normal) {
                skip(in, (size + 511) / 512 * 512);
                continue;
            }
            long padded = (size + 511) / 512 * 512;
            byte[] data = new byte[(int) padded];
            if (!readFully(in, data, 0)) {
                Log.w(TAG, "tar stream ended mid-data at " + name);
                break;
            }
            if (name.endsWith(".upk") && size > 0) {
                byte[] exact = new byte[(int) size];
                System.arraycopy(data, 0, exact, 0, (int) size);
                files.add(exact);
            }
        }
        Log.i(TAG, "tar entries=" + entries + " upks=" + files.size());
        return files;
    }

    // ---------------------------------------------------------------- 解析

    /** 解析单个 upk：config.json 出身份，pages/*.json 出槽位绑定。 */
    private static void parseUpk(byte[] upk, Map<String, String[]> profiles,
            Map<String, String> identity) {
        String sid = null;
        List<String[]> valueBinds = new ArrayList<>();   // {region, field}
        List<String[]> percentBinds = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(upk))) {
            ZipEntry entry;
            byte[] buffer = new byte[65536];
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.equals("config.json")) {
                    String json = readZip(zip, buffer);
                    JSONObject root = new JSONObject(json);
                    JSONObject ident = root.optJSONObject("identifier");
                    if (ident != null) {
                        sid = ident.optString("id", null);
                        identity.put(sid, ident.optString("name", ""));
                    }
                } else if (sid != null && name.startsWith("pages/") && name.endsWith(".json")) {
                    String json = readZip(zip, buffer);
                    collectBinds(json, valueBinds, percentBinds);
                } else {
                    continue;
                }
            }
        } catch (Throwable error) {
            // 单卡解析失败不影响其它卡，但要留下指纹便于排查误杀。
            Log.w(TAG, "parseUpk failed sid=" + sid + " err=" + error);
            return;
        }
        if (sid == null) {
            Log.i(TAG, "parseUpk no-sid skipped");
            return;
        }
        String title = rank(valueBinds, percentBinds, true);
        String body = rank(valueBinds, percentBinds, false);
        if (title.isEmpty() && body.isEmpty()) {
            Log.i(TAG, "parseUpk empty sid=" + sid
                    + " values=" + valueBinds.size() + " percents=" + percentBinds.size());
            return;
        }
        StringBuilder progress = new StringBuilder();
        for (String[] p : sortedFields(percentBinds, true)) {
            if (progress.length() > 0) progress.append('|');
            progress.append(p[0]);
        }
        profiles.put(sid, new String[]{title, body, progress.toString()});
    }

    /**
     * 抽取页面 JSON 的槽位绑定。祖先链只保留<b>槽位语义键</b>（{@link #isSlotKey}）：
     * ULE 模板里 apiversion/styles/actions/btnonclick 等纯结构键与渲染语义无关，
     * 且 btnonclick 这类键含 "btn" 字样，会把整个绑定误杀（实测美团 46 个绑定
     * 全军覆没）——所以结构键不进 context，排除词只对字段名判定。
     */
    private static void collectBinds(String json, List<String[]> valueBinds,
            List<String[]> percentBinds) {
        Matcher regions = REGION.matcher(json);
        List<int[]> marks = new ArrayList<>(); // {pos, len}
        List<String> names = new ArrayList<>();
        while (regions.find()) {
            marks.add(new int[]{regions.start(), regions.group(1).length()});
            names.add(regions.group(1));
        }
        Matcher binds = BIND.matcher(json);
        int order = 0;
        while (binds.find()) {
            String attr = binds.group(1);
            String field = binds.group(2).trim();
            if (field.startsWith("$") || field.startsWith("!")) continue;
            // 祖先链：绑定位置之前的对象键，只收槽位语义键（叶槽位 → 卡片区）。
            StringBuilder slots = new StringBuilder();
            int counted = 0;
            String region = "";
            for (int i = marks.size() - 1; i >= 0 && counted < 8; i--, counted++) {
                String key = names.get(i).toLowerCase(Locale.ROOT);
                if (isSlotKey(key)) {
                    slots.append(key).append(',');
                    if (region.isEmpty() && regionWeight(key) > 0) region = key;
                }
            }
            String context = field.toLowerCase(Locale.ROOT)
                    + (slots.length() > 0 ? "," + slots : "");
            if (attr.equals("percent") || attr.equals("current") || attr.equals("progress")) {
                percentBinds.add(new String[]{field, context, region,
                        String.valueOf(order++)});
            } else if (attr.equals("value")) {
                valueBinds.add(new String[]{field, context, region,
                        String.valueOf(order++)});
            }
        }
    }

    /**
     * 槽位语义键：ULE 模板中直接表达渲染槽位的键名（平台约定）。
     * 卡片区域（区域权重用）+ 文本槽（词性继承用）。事件/样式/动作等
     * 结构键一律不算——它们出现在几乎所有绑定的祖先链里，无判别力。
     */
    private static boolean isSlotKey(String key) {
        return regionWeight(key) > 0
                || key.contains("trailing") || key.contains("leading")
                || key.contains("subtitle") || key.contains("secondary")
                || key.contains("textleft") || key.contains("textright")
                || key.contains("lefttext") || key.contains("righttext");
    }

    /** 区域权重：compact/胶囊区 4 > expanded/大卡 3 > 中卡 2 > fluid/小卡 1 > 其它 0。 */
    private static int regionWeight(String region) {
        String r = region == null ? "" : region.toLowerCase(Locale.ROOT);
        if (r.contains("compact") || r.contains("capsule")) return 4;
        if (r.contains("expand") || r.equals("card") || r.contains("big")) return 3;
        if (r.contains("middle")) return 2;
        if (r.contains("fluid") || r.contains("small")) return 1;
        return 0;
    }

    /**
     * 词性权重。context = 字段名 + 槽位键（collectBinds 已过滤结构键）。
     * 排除词只对<b>字段名</b>判定（btnSee/voiceLabel/button 这类非内容字段），
     * 槽位键不参与排除——否则渲染文件里 icon/animation 对象附近的绑定被连坐。
     * 词性继承自槽位键：capsuleCardStatus 在 trailing 槽下归正文，capsuleTextLeft
     * 在 textLeft 槽下归标题。判定顺序敏感：desc/trailing/subtitle/secondary
     * 先于 status/title/primary（cardStatusDesc 含 status 但语义是描述）。
     */
    private static int posWeight(String context, boolean title) {
        String field = context.contains(",")
                ? context.substring(0, context.indexOf(',')) : context;
        if (field.contains("button") || field.contains("btn") || field.contains("voice")
                || field.contains("icon") || field.contains("image")
                || field.contains("img") || field.contains("logo")
                || field.contains("lottie") || field.contains("poster")
                || field.contains("anim") || field.contains("uri")
                || field.contains("blank") || field.contains("print")
                || field.startsWith("lc")) return -1;
        if (title) {
            if (context.contains("desc") || context.contains("trailing")
                    || context.contains("subtitle") || context.contains("secondary")
                    || context.contains("summary") || context.contains("textright")
                    || context.contains("righttext")) return 0;
            if (context.contains("leading") || context.contains("title")
                    || context.contains("name") || context.contains("status")
                    || context.contains("primary") || context.contains("textleft")
                    || context.contains("lefttext")) return 2;
            return 0;
        }
        if (context.contains("primary")) return 0;
        if (context.contains("desc") || context.contains("trailing")
                || context.contains("content") || context.contains("sub")
                || context.contains("summary") || context.contains("info")
                || context.contains("tips") || context.contains("textright")
                || context.contains("righttext") || context.contains("projected")
                || context.contains("deliver")) return 1;
        return 0;
    }

    /** 文本候选排序：title 取词性 2 按「区域×词性」分；body 取词性 1/2 按区域分。 */
    private static String rank(List<String[]> valueBinds, List<String[]> percentBinds,
            boolean title) {
        List<String[]> pool = new ArrayList<>();
        for (String[] bind : valueBinds) {
            int pos = posWeight(bind[1], title);
            if (pos <= 0) continue;
            pool.add(new String[]{bind[0],
                    String.valueOf(regionWeight(bind[2]) * 10 + pos), bind[3]});
        }
        StringBuilder out = new StringBuilder();
        for (String[] field : sortedPool(pool)) {
            if (out.length() > 0) out.append('|');
            out.append(field[0]);
        }
        return out.toString();
    }

    /** 候选去重按分数降序（同分按 JSON 出现位置），最多 5 个。 */
    private static List<String[]> sortedPool(List<String[]> pool) {
        Collections.sort(pool, (a, b) -> {
            int diff = Integer.parseInt(b[1]) - Integer.parseInt(a[1]);
            return diff != 0 ? diff
                    : Integer.parseInt(a[2]) - Integer.parseInt(b[2]);
        });
        List<String[]> out = new ArrayList<>();
        for (String[] item : pool) {
            boolean dup = false;
            for (String[] kept : out) if (kept[0].equals(item[0])) dup = true;
            if (!dup) out.add(item);
            if (out.size() >= 5) break;
        }
        return out;
    }

    /** 进度候选排序：current/curr 优先，其次区域权重降序。 */
    private static List<String[]> sortedFields(List<String[]> percentBinds, boolean unused) {
        List<String[]> pool = new ArrayList<>();
        for (String[] bind : percentBinds) {
            String f = bind[0].toLowerCase(Locale.ROOT);
            int bonus = f.contains("current") || f.contains("curr") ? 5
                    : f.contains("middle") ? 2 : 0;
            pool.add(new String[]{bind[0],
                    String.valueOf(bonus * 10 + regionWeight(bind[2])), bind[3]});
        }
        Collections.sort(pool, (a, b) -> {
            int diff = Integer.parseInt(b[1]) - Integer.parseInt(a[1]);
            return diff != 0 ? diff
                    : Integer.parseInt(a[2]) - Integer.parseInt(b[2]);
        });
        List<String[]> out = new ArrayList<>();
        for (String[] item : pool) {
            boolean dup = false;
            for (String[] kept : out) if (kept[0].equals(item[0])) dup = true;
            if (!dup) out.add(item);
            if (out.size() >= 5) break;
        }
        return out;
    }

    // ---------------------------------------------------------------- IO 工具

    private static String readZip(InputStream in, byte[] buffer) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            int n = in.read(buffer);
            if (n < 0) break;
            out.write(buffer, 0, n);
        }
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String readAll(InputStream in) throws Exception {
        return readZip(in, new byte[65536]);
    }

    private static boolean readFully(InputStream in, byte[] target, int offset) throws Exception {
        int need = target.length - offset;
        int got = 0;
        while (got < need) {
            int n = in.read(target, offset + got, need - got);
            if (n < 0) return false;
            got += n;
        }
        return true;
    }

    private static void skip(InputStream in, long count) throws Exception {
        long left = count;
        while (left > 0) {
            long n = in.skip(left);
            if (n <= 0) {
                if (in.read() < 0) return;
                left -= 1;
            } else {
                left -= n;
            }
        }
    }

    private static String cstr(byte[] block, int offset, int limit) {
        int end = offset;
        while (end < offset + limit && block[end] != 0) end++;
        return new String(block, offset, end - offset,
                java.nio.charset.StandardCharsets.UTF_8).trim();
    }

    private static long octal(byte[] block, int offset, int limit) {
        long value = 0;
        for (int i = offset; i < offset + limit; i++) {
            byte b = block[i];
            if (b == 0 || b == ' ') break;
            if (b < '0' || b > '7') continue;
            value = value * 8 + (b - '0');
        }
        return value;
    }
}
