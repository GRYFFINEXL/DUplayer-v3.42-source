import com.duplayer.app.data.LumenExtractors;
import com.duplayer.app.data.YtDlpUpdater;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

/** v3.26 解析层 JVM 运行测试（真实执行编译后的 Kotlin 代码，非静态字符串检查）。 */
public class ResolverTest {
    static int pass = 0, fail = 0, skip = 0;
    static void check(String name, boolean cond, String detail) {
        if (cond) pass++; else fail++;
        System.out.println((cond ? "  PASS  " : "  FAIL  ") + name + (detail == null || detail.isEmpty() ? "" : "  | " + detail));
    }
    static void check(String name, boolean cond) { check(name, cond, ""); }
    static void skip(String name, String why) { skip++; System.out.println("  SKIP  " + name + "  | " + why); }

    static Object call(Object target, Class<?> c, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = c.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    public static void main(String[] a) throws Exception {
        System.out.println("=== DuPlayer v3.26 解析层 JVM 单测 ===");
        Class<?> ex = LumenExtractors.class, upd = YtDlpUpdater.class;
        Object E = ex.getField("INSTANCE").get(null);
        Object U = upd.getField("INSTANCE").get(null);

        // ---------------------------------------------------------- 1 URL 处理
        System.out.println("\n[1] 链接提取 / 规范化");
        check("从分享文案提取 URL",
            "https://www.bilibili.com/video/BV1GJ411x7h7".equals(
                E.getClass().getMethod("extractUrl", String.class).invoke(E,
                    "【标题】来看看这个 https://www.bilibili.com/video/BV1GJ411x7h7 复制打开")),
            "");
        check("处理 \\u002F 转义链接",
            E.getClass().getMethod("extractUrl", String.class).invoke(E,
                "https:\\u002F\\u002Fwww.douyin.com\\u002Fvideo\\u002F123").toString().contains("douyin"), "");
        String n = (String) E.getClass().getMethod("normalizeUrl", String.class).invoke(E,
            "https://www.bilibili.com/video/BV1GJ411x7h7?p=2&utm_source=xx&spm_id_from=333&vd_source=abc&t=30");
        check("规范化保留 p/t 参数", n.contains("p=2") && n.contains("t=30"), n);
        check("规范化移除跟踪参数", !n.contains("utm_") && !n.contains("spm_id_from") && !n.contains("vd_source"), n);
        check("hostOf 正确", "www.bilibili.com".equals(
            E.getClass().getMethod("hostOf", String.class).invoke(E, "https://www.bilibili.com/video/BV1")));

        // ---------------------------------------------------------- 2 直链 / 标签
        System.out.println("\n[2] 直链识别 / 站点标签");
        check("m3u8 判为 hls", "hls".equals(E.getClass().getMethod("directMediaKind", String.class)
            .invoke(E, "https://x.com/live/index.m3u8?token=abc")));
        check("mp4 判为 binary", "binary".equals(E.getClass().getMethod("directMediaKind", String.class)
            .invoke(E, "https://x.com/a/b.mp4")));
        check("普通网页不判为直链", E.getClass().getMethod("directMediaKind", String.class)
            .invoke(E, "https://www.bilibili.com/video/BV1") == null);
        for (String[] c : new String[][]{
            {"bilibili.com", "哔哩哔哩"}, {"v.douyin.com", "抖音"},
            {"www.xiaohongshu.com", "小红书"}, {"weibo.com", "微博"},
            {"ixigua.com", "西瓜视频"}, {"www.youtube.com", "YouTube"}}) {
            String got = (String) E.getClass().getMethod("sourceLabel", String.class).invoke(E, c[0]);
            check("站点标签 " + c[0], c[1].equals(got), got);
        }

        // ---------------------------------------------------------- 3 端到端解析
        System.out.println("\n[3] 端到端解析（本地 mock 服务）");
        try {
            @SuppressWarnings("unchecked")
            kotlin.Pair<Object, String> r = (kotlin.Pair<Object, String>) E.getClass()
                .getMethod("extractBlocking", String.class, Integer.class)
                .invoke(E, "http://127.0.0.1:18892/sample.mp4", null);
            Object res = r.getFirst();
            String title = (String) res.getClass().getMethod("getTitle").invoke(res);
            List<?> cs = (List<?>) res.getClass().getMethod("getCandidates").invoke(res);
            check("直链解析成功", cs.size() >= 1, title + " / " + cs.size() + " 候选");
            Object c0 = cs.get(0);
            check("直链候选带 Referer", ((Map<?, ?>) c0.getClass().getMethod("getHeaders").invoke(c0))
                .containsKey("Referer"));
            check("直链候选 mime 正确", "video/mp4".equals(c0.getClass().getMethod("getMime").invoke(c0)),
                String.valueOf(c0.getClass().getMethod("getMime").invoke(c0)));
        } catch (Exception e) { e.printStackTrace(System.out); check("直链解析成功", false, String.valueOf(e)); }

        try {
            @SuppressWarnings("unchecked")
            kotlin.Pair<Object, String> r = (kotlin.Pair<Object, String>) E.getClass()
                .getMethod("extractBlocking", String.class, Integer.class)
                .invoke(E, "http://127.0.0.1:18892/testpage", null);
            Object res = r.getFirst();
            List<?> cs = (List<?>) res.getClass().getMethod("getCandidates").invoke(res);
            String title = (String) res.getClass().getMethod("getTitle").invoke(res);
            check("通用网页解析出多档候选", cs.size() >= 2, title + " / " + cs.size() + " 候选");
            List<String> urls = new ArrayList<>();
            for (Object c : cs) urls.add(String.valueOf(c.getClass().getMethod("getUrl").invoke(c)));
            check("提取到 <video> 源", urls.stream().anyMatch(u -> u.contains("v1080.mp4")), urls.toString());
            check("提取到内联状态源", urls.stream().anyMatch(u -> u.contains("v720.mp4") || u.contains("v480.mp4")), urls.toString());
            check("HLS 源标注 hls 类型", cs.stream().anyMatch(c -> {
                try { return "hls".equals(c.getClass().getMethod("getKind").invoke(c)); } catch (Exception e) { return false; }
            }), "");
        } catch (Exception e) { e.printStackTrace(System.out); check("通用网页解析出多档候选", false, String.valueOf(e)); }

        // B 站真实接口（沙盒出口对 api.bilibili.com 有策略限制，失败记为 SKIP）
        try {
            @SuppressWarnings("unchecked")
            kotlin.Pair<Object, String> r = (kotlin.Pair<Object, String>) E.getClass()
                .getMethod("extractBlocking", String.class, Integer.class)
                .invoke(E, "https://www.bilibili.com/video/BV1GJ411x7h7", null);
            List<?> cs = (List<?>) r.getFirst().getClass().getMethod("getCandidates").invoke(r.getFirst());
            check("B 站真实解析出候选", cs.size() >= 1, cs.size() + " 档");
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            skip("B 站真实解析", "沙盒出口策略限制：" + cause.getClass().getSimpleName() + " " + cause.getMessage());
        }

        // ---------------------------------------------------------- 4 WBI 签名
        System.out.println("\n[4] B 站 WBI 签名（反射调用私有实现）");
        try {
            Object q = call(E, ex, "signed",
                new Class<?>[]{Map.class, kotlin.Pair.class},
                new LinkedHashMap<String, String>(Map.of("bvid", "BV1GJ411x7h7", "cid", "1")), null);
            String s = String.valueOf(q);
            check("无签名回退生成查询串", s.contains("bvid=") && s.contains("wts="), s);
            Field keys = ex.getDeclaredField("wbiKeys"); keys.setAccessible(true);
            keys.set(null, new kotlin.Pair<>("7cd084941338484aae1ad9425b84077c", "4932caff0ff746eab6f01bf08b70ac"));
            q = call(E, ex, "signed", new Class<?>[]{Map.class, kotlin.Pair.class},
                new LinkedHashMap<String, String>(Map.of("bvid", "BV1GJ411x7h7")), keys.get(null));
            s = String.valueOf(q);
            check("WBI 生成 w_rid", s.contains("w_rid="), s);
            String rid = Arrays.stream(s.split("&")).filter(x -> x.startsWith("w_rid=")).findFirst().orElse("");
            check("w_rid 为 32 位 MD5", rid.substring(6).matches("[0-9a-f]{32}"), rid);
            check("签名参数按字典序", s.indexOf("bvid=") < s.indexOf("w_rid=") && s.indexOf("w_rid=") < s.indexOf("wts="), s);
        } catch (Throwable t) { t.printStackTrace(System.out); check("WBI 签名可调用", false, t.toString()); }

        try {
            String l120 = (String) call(E, ex, "qnLabel", new Class<?>[]{int.class}, 120);
            String l80 = (String) call(E, ex, "qnLabel", new Class<?>[]{int.class}, 80);
            Object sz = call(E, ex, "qnSize", new Class<?>[]{int.class}, 120);
            check("120 档为 4K 超清", l120.contains("4K"), l120);
            check("80 档为 1080P", l80.contains("1080P"), l80);
            check("120 档尺寸 3840x2160", String.valueOf(sz).contains("3840") && String.valueOf(sz).contains("2160"),
                String.valueOf(sz));
        } catch (Throwable t) { check("画质档位映射", false, t.toString()); }

        // ---------------------------------------------------------- 5 yt-dlp 更新器
        System.out.println("\n[5] yt-dlp 版本 / 站点规则");
        check("内置基线 2026.12.12", "2026.12.12".equals(upd.getField("BASELINE_VERSION").get(null)));
        try {
            boolean newer = (Boolean) call(U, upd, "isNewer", new Class<?>[]{String.class, String.class},
                "2026.12.13", "2026.12.12");
            boolean older = (Boolean) call(U, upd, "isNewer", new Class<?>[]{String.class, String.class},
                "2026.12.12", "2026.12.13");
            check("版本号比较正确", newer && !older, "");
        } catch (Throwable t) { check("版本号比较正确", false, t.toString()); }
        try {
            String md = new String(Files.readAllBytes(Paths.get("/data/workspace/supportedsites.md")), "UTF-8");
            @SuppressWarnings("unchecked")
            List<String> keys = (List<String>) U.getClass().getMethod("parseSiteKeys", String.class).invoke(U, md);
            check("站点规则解析 >= 1000", keys.size() >= 1000, String.valueOf(keys.size()));
            for (String k : new String[]{"bilibili", "douyin", "xiaohongshu", "weibo", "ixigua", "youtube"})
                check("规则含 " + k, keys.contains(k));
        } catch (Throwable t) { check("站点规则解析", false, t.toString()); }
        try {
            Object v = U.getClass().getMethod("latestVersion", boolean.class).invoke(U, true);
            if (v == null) skip("上游版本探测", "网络不可达或全部限流");
            else {
                String got = String.valueOf(v.getClass().getMethod("getFirst").invoke(v));
                String from = String.valueOf(v.getClass().getMethod("getSecond").invoke(v));
                check("上游最新版本 2026.12.12", got.contains("2026.12.12"), got + " 来源=" + from);
            }
        } catch (Throwable t) { skip("上游版本探测", t.toString()); }

        System.out.println("\n=== 汇总: " + pass + " PASS / " + fail + " FAIL / " + skip + " SKIP ===");
        System.exit(fail == 0 ? 0 : 1);
    }
}
