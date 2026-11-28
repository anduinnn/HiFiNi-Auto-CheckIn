package cloud.ohiyou.utils;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * hifihi.com 风控（/_guard/auto.js）自动验证拦截器
 * <p>
 * 该站点在首次请求时返回 200 + {@code <script src="/_guard/auto.js"></script>}，
 * 并通过 Set-Cookie 下发 guard 值；浏览器执行 auto.js 计算 guardret 后重新请求，
 * 服务端校验通过后下发 _ok1_ cookie，后续请求携带 _ok1_ 即可直接放行。
 * <p>
 * 本拦截器在 Java 侧模拟 auto.js 的计算逻辑，遇到验证时自动计算并重试，对上层调用透明。
 *
 * @author ohiyou
 */
public class GuardChallengeInterceptor implements Interceptor {

    private static final Logger logger = LoggerFactory.getLogger(GuardChallengeInterceptor.class);

    /** 验证脚本标识 */
    private static final String CHALLENGE_MARK = "_guard/auto.js";
    private static final String COOKIE_GUARD = "guard";
    private static final String COOKIE_GUARD_RET = "guardret";
    private static final String COOKIE_OK1 = "_ok1_";
    /** 验证通过标识缓存有效期（毫秒）。服务端 Max-Age 为 7 天，这里保守取 1 小时 */
    private static final long OK1_CACHE_TTL_MS = 60 * 60 * 1000L;
    /** 等价于 JS 的 parseInt(str, 10)：忽略前导空白，可选正负号，后跟连续数字 */
    private static final Pattern LEADING_INT = Pattern.compile("^\\s*([+-]?\\d+)");

    /** 验证通过标识缓存，key = host + 原始 Cookie 请求头（即按用户隔离） */
    private static final ConcurrentHashMap<String, CachedOk1> OK1_CACHE = new ConcurrentHashMap<>();

    private static final class CachedOk1 {
        private final String value;
        private final long createdAt;

        CachedOk1(String value, long createdAt) {
            this.value = value;
            this.createdAt = createdAt;
        }
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request original = chain.request();
        // 已有验证通过标识时直接携带，避免重复触发验证
        Request request = withCachedOk1(original);

        Response response = chain.proceed(request);
        if (!isChallenge(response)) {
            cacheOk1(original, response);
            return response;
        }

        // isChallenge 已保证 guard cookie 存在且非空
        String guard = firstCookieValue(response.headers("Set-Cookie"), COOKIE_GUARD);
        response.close();

        String guardRet = computeGuardRet(guard);
        Request retry = original.newBuilder()
                .header("Cookie", upsertCookie(original.header("Cookie"),
                        COOKIE_GUARD, guard, COOKIE_GUARD_RET, guardRet))
                .build();
        logger.info("检测到风控验证，已计算 guardret 并自动重试: {}", original.url());

        Response retryResponse = chain.proceed(retry);
        if (isChallenge(retryResponse)) {
            logger.error("携带 guardret 重试后仍被风控拦截，请检查 auto.js 算法是否变更: {}", original.url());
        } else {
            cacheOk1(original, retryResponse);
        }
        return retryResponse;
    }

    /**
     * 判断响应是否为风控验证页面
     */
    static boolean isChallenge(Response response) throws IOException {
        String guard = firstCookieValue(response.headers("Set-Cookie"), COOKIE_GUARD);
        if (guard == null || guard.isEmpty()) {
            return false;
        }
        // 二次确认响应体是验证脚本，避免误判
        String body = response.peekBody(256).string();
        return body.contains(CHALLENGE_MARK);
    }

    /**
     * 模拟 auto.js 中 setRet 的计算逻辑：
     * <pre>
     *   var key = guard.substr(0, 8);
     *   var num_plain = parseInt(guard.substr(12), 10);
     *   var guard_arg = num_plain * 2 + 18 - 2;
     *   var encrypted = a(guard_arg.toString(), key);   // base64(rc4(明文, key))
     * </pre>
     *
     * @param guard 服务端下发的 guard cookie 值
     * @return guardret cookie 值
     */
    public static String computeGuardRet(String guard) {
        String key = guard.substring(0, Math.min(8, guard.length()));
        String numText = guard.length() > 12 ? guard.substring(12) : "";
        Matcher matcher = LEADING_INT.matcher(numText);
        // parseInt 解析失败时结果为 NaN，而 (NaN).toString() 为 "NaN"
        String plain = matcher.find() ? String.valueOf(Long.parseLong(matcher.group(1)) * 2 + 16) : "NaN";

        byte[] encrypted = rc4(plain.getBytes(StandardCharsets.ISO_8859_1), key.getBytes(StandardCharsets.ISO_8859_1));
        return Base64.getEncoder().encodeToString(encrypted);
    }

    /**
     * RC4 加解密（与 auto.js 中的 rc4 实现一致）
     */
    private static byte[] rc4(byte[] data, byte[] key) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) {
            s[i] = i;
        }
        for (int i = 0, j = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xFF)) % 256;
            swap(s, i, j);
        }

        byte[] out = new byte[data.length];
        for (int k = 0, i = 0, j = 0; k < data.length; k++) {
            i = (i + 1) % 256;
            j = (j + s[i]) % 256;
            swap(s, i, j);
            out[k] = (byte) (data[k] ^ s[(s[i] + s[j]) % 256]);
        }
        return out;
    }

    private static void swap(int[] s, int i, int j) {
        int tmp = s[i];
        s[i] = s[j];
        s[j] = tmp;
    }

    /**
     * 若缓存中存在该用户的 _ok1_，则将其附加到请求的 Cookie 头中
     */
    private static Request withCachedOk1(Request request) {
        String userCookie = request.header("Cookie");
        if (userCookie == null) {
            return request;
        }
        String key = cacheKey(request.url().host(), userCookie);
        CachedOk1 cached = OK1_CACHE.get(key);
        if (cached == null) {
            return request;
        }
        if (System.currentTimeMillis() - cached.createdAt > OK1_CACHE_TTL_MS) {
            OK1_CACHE.remove(key);
            return request;
        }
        return request.newBuilder()
                .header("Cookie", upsertCookie(userCookie, COOKIE_OK1, cached.value))
                .build();
    }

    /**
     * 从响应的 Set-Cookie 中提取 _ok1_ 并缓存（服务端清除该 cookie 时同步移除缓存）
     */
    private static void cacheOk1(Request original, Response response) {
        String userCookie = original.header("Cookie");
        if (userCookie == null) {
            return;
        }
        String ok1 = firstCookieValue(response.headers("Set-Cookie"), COOKIE_OK1);
        if (ok1 == null) {
            return;
        }
        String key = cacheKey(original.url().host(), userCookie);
        if (ok1.isEmpty()) {
            OK1_CACHE.remove(key);
        } else {
            OK1_CACHE.put(key, new CachedOk1(ok1, System.currentTimeMillis()));
            logger.debug("已缓存风控验证通过标识 {}", COOKIE_OK1);
        }
    }

    private static String cacheKey(String host, String userCookie) {
        return host + "\n" + userCookie;
    }

    /**
     * 从 Set-Cookie 头列表中查找第一个指定名称的 cookie 值
     *
     * @return cookie 值（可能为空串），不存在时返回 null
     */
    static String firstCookieValue(List<String> setCookieHeaders, String name) {
        if (setCookieHeaders == null) {
            return null;
        }
        for (String header : setCookieHeaders) {
            if (header == null) {
                continue;
            }
            String pair = header.split(";", 2)[0].trim();
            int eq = pair.indexOf('=');
            if (eq <= 0 || !pair.substring(0, eq).trim().equals(name)) {
                continue;
            }
            return pair.substring(eq + 1).trim();
        }
        return null;
    }

    /**
     * 在 Cookie 请求头中设置（新增或覆盖）指定的 cookie，参数格式为 name1, value1, name2, value2, ...
     */
    static String upsertCookie(String cookieHeader, String... nameValuePairs) {
        List<String> kept = new ArrayList<>();
        if (cookieHeader != null && !cookieHeader.trim().isEmpty()) {
            for (String segment : cookieHeader.split(";")) {
                String trimmed = segment.trim();
                int eq = trimmed.indexOf('=');
                String name = eq >= 0 ? trimmed.substring(0, eq).trim() : trimmed;
                if (name.isEmpty() || containsName(nameValuePairs, name)) {
                    continue;
                }
                kept.add(trimmed);
            }
        }
        for (int i = 0; i + 1 < nameValuePairs.length; i += 2) {
            kept.add(nameValuePairs[i] + "=" + nameValuePairs[i + 1]);
        }
        return String.join("; ", kept);
    }

    private static boolean containsName(String[] nameValuePairs, String name) {
        for (int i = 0; i + 1 < nameValuePairs.length; i += 2) {
            if (nameValuePairs[i].equals(name)) {
                return true;
            }
        }
        return false;
    }
}
