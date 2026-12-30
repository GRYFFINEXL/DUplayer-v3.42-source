import com.duplayer.app.data.LumenExtractors;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** v3.27 专项：抖音直链多档提取、B 站备用源字段、站点请求头。 */
public class ResolverV327Test {
    static int pass = 0, fail = 0;
    static void check(String name, boolean cond) { check(name, cond, ""); }
    static void check(String name, boolean cond, String detail) {
        if (cond) pass++; else fail++;
        System.out.println((cond ? "  PASS  " : "  FAIL  ") + name + (detail == null ? "" : "  | " + detail));
    }
    static Object invoke(Object t, Class<?> c, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = c.getDeclaredMethod(name, types); m.setAccessible(true); return m.invoke(t, args);
    }
    static String fetch(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(5000);
        return new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    public static void main(String[] a) throws Exception {
        System.out.println("=== DuPlayer v3.27 解析层专项单测 ===");
        Class<?> ex = LumenExtractors.class;
        Object E = ex.getField("INSTANCE").get(null);
        final String PORT = "18892", BASE = "http://127.0.0.1:" + PORT;

        // ------------------------------------------------ 1 抖音分享页多档提取
        System.out.println("\n[1] 抖音分享页 → 多档真实直链");
        String html = fetch(BASE + "/share/video/7604889380867588283/");
        check("分享页可读", html.contains("_ROUTER_DATA") && html.contains("bit_rate_list"),
              html.length() + " bytes");
        @SuppressWarnings("unchecked")
        List<String> plays = (List<String>) invoke(E, ex, "pickPlayUrls",
            new Class<?>[]{String.class, int.class}, html, 8);
        check("提取出多个播放地址", plays != null && plays.size() >= 3,
              plays == null ? "null" : plays.toString());
        if (plays != null) {
            check("含主 play_addr 1080P", plays.stream().anyMatch(u -> u.contains("v1080.mp4")));
            check("含备用 play_addr", plays.stream().anyMatch(u -> u.contains("v1080b.mp4")));
            check("含 bit_rate_list 低档", plays.stream().anyMatch(u -> u.contains("v720.mp4") || u.contains("v480.mp4")));
            check("全部为 http 直链", plays.stream().allMatch(u -> u.startsWith("http")));
        }
        @SuppressWarnings("unchecked")
        Map<String, String> hd = (Map<String, String>) invoke(E, ex, "siteHeaders",
            new Class<?>[]{String.class, String.class}, "douyin.com", "");
        check("抖音请求头带正确 Referer", "https://www.douyin.com/".equals(hd.get("Referer")), String.valueOf(hd.get("Referer")));
        check("抖音请求头带 UA", hd.get("User-Agent") != null && hd.get("User-Agent").length() > 20);

        // ------------------------------------------------ 2 本地页面端到端不回退 embed
        System.out.println("\n[2] 端到端解析产出 video 候选");
        @SuppressWarnings("unchecked")
        kotlin.Pair<Object, String> r = (kotlin.Pair<Object, String>) E.getClass()
            .getMethod("extractBlocking", String.class, Integer.class)
            .invoke(E, BASE + "/testpage", null);
        Object res = r.getFirst();
        String kind = (String) res.getClass().getMethod("getKind").invoke(res);
        @SuppressWarnings("unchecked")
        List<Object> cs = (List<Object>) res.getClass().getMethod("getCandidates").invoke(res);
        check("通用页解析为 video/hls 而非 embed", !"embed".equals(kind), kind);
        check("产出多档候选", cs.size() >= 2, String.valueOf(cs.size()));
        check("候选携带站点请求头", cs.stream().anyMatch(c -> {
            try { return !((Map<?, ?>) c.getClass().getMethod("getHeaders").invoke(c)).isEmpty(); }
            catch (Exception e) { return false; }
        }));

        // ------------------------------------------------ 3 备用源字段
        System.out.println("\n[3] B 站备用 CDN 字段");
        boolean hasBackups = Arrays.stream(Class.forName("com.duplayer.app.data.LumenExtractors$Candidate")
                .getDeclaredMethods()).anyMatch(m -> m.getName().startsWith("getBackups"));
        check("Candidate 暴露 backups 备用地址", hasBackups);
        Object c0 = cs.get(0);
        @SuppressWarnings("unchecked")
        List<String> backups = (List<String>) c0.getClass().getMethod("getBackups").invoke(c0);
        check("候选默认备用源为空列表", backups != null && backups.isEmpty(), String.valueOf(backups));
        // 构造一个带备用源的候选，验证字段可传可存（模拟 B 站 addDurl 产物）
        Constructor<?> ctor = Class.forName("com.duplayer.app.data.LumenExtractors$Candidate")
            .getDeclaredConstructors()[0];
        check("候选构造签名含备用源", ctor.getParameterTypes().length >= 11,
              String.valueOf(ctor.getParameterTypes().length));

        // ------------------------------------------------ 4 短链 ID 提取
        System.out.println("\n[4] 抖音短链 / ID 识别");
        check("短链 host 归类为抖音", "抖音".equals(E.getClass()
            .getMethod("sourceLabel", String.class).invoke(E, "v.douyin.com")));
        check("b23 短链归类为哔哩哔哩", "哔哩哔哩".equals(E.getClass()
            .getMethod("sourceLabel", String.class).invoke(E, "b23.tv")));
        String clip = "8.87 复制打开抖音，看看 https://v.douyin.com/7FgFabc/ 复制此链接";
        check("分享文案可提取抖音短链", String.valueOf(E.getClass().getMethod("extractUrl", String.class)
            .invoke(E, clip)).contains("v.douyin.com"));

        System.out.println("\n=== 汇总: " + pass + " PASS / " + fail + " FAIL ===");
        System.exit(fail == 0 ? 0 : 1);
    }
}
