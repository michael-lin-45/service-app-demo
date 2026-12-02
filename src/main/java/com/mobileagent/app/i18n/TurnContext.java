package com.mobileagent.app.i18n;

import com.mobileagent.app.observability.SpringProductReceipt;
import com.mobileagent.app.observability.SpringTransferReceipt;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一轮请求的冻结语言与可选产品 code。
 * 会话偏好只在请求入口读取；在途轮次保存自己的副本，后到的请求不能改写它。
 */
public final class TurnContext {

    public record Frozen(String turnId, String locale, String productCode, List<String> productCodes,
                         com.mobileagent.app.execution.CancellationToken cancellation,
                         SpringProductReceipt.Capture productReceipt,
                         SpringTransferReceipt.Capture transferReceipt) {
        public Frozen(String turnId, String locale, String productCode, List<String> productCodes,
                com.mobileagent.app.execution.CancellationToken cancellation,
                SpringProductReceipt.Capture productReceipt) {
            this(turnId, locale, productCode, productCodes, cancellation, productReceipt, null);
        }

        public Frozen(String turnId, String locale, String productCode, List<String> productCodes,
                com.mobileagent.app.execution.CancellationToken cancellation) {
            this(turnId, locale, productCode, productCodes, cancellation, null);
        }
        public Frozen(String turnId, String locale, String productCode) {
            this(turnId, locale, productCode, List.of(), new com.mobileagent.app.execution.CancellationToken());
        }
        public Frozen(String turnId, String locale, String productCode, List<String> productCodes) {
            this(turnId, locale, productCode, productCodes, new com.mobileagent.app.execution.CancellationToken());
        }
        public Frozen {
            if (cancellation == null) cancellation = new com.mobileagent.app.execution.CancellationToken();
            locale = AppLocale.orDefault(locale);
            if (productCode != null && productCode.isBlank()) {
                productCode = null;
            }
            List<String> normalized = new java.util.ArrayList<>();
            if (productCodes != null) {
                for (String code : productCodes) {
                    if (code != null && !code.isBlank() && !normalized.contains(code.trim())) {
                        normalized.add(code.trim());
                    }
                }
            }
            productCodes = List.copyOf(normalized);
            // 单值兼容：只带一个代码时，等价于旧版 productCode。
            if (productCode == null && productCodes.size() == 1) {
                productCode = productCodes.get(0);
            }
        }
    }

    private static final ThreadLocal<Frozen> CURRENT = new ThreadLocal<>();
    private static final ConcurrentHashMap<String, Frozen> BY_TURN = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<String>> BY_SESSION = new ConcurrentHashMap<>();

    private TurnContext() {
    }

    public static void open(String sessionId, Frozen frozen) {
        if (frozen == null) {
            return;
        }
        CURRENT.set(frozen);
        BY_TURN.put(frozen.turnId(), frozen);
        if (sessionId != null && !sessionId.isBlank()) {
            BY_SESSION.compute(sessionId, (key, existing) -> {
                List<String> ids = existing == null ? new ArrayList<>() : existing;
                if (!ids.contains(frozen.turnId())) {
                    ids.add(frozen.turnId());
                }
                return ids;
            });
        }
    }

    public static Frozen current() {
        Frozen frozen = CURRENT.get();
        if (frozen == null || !BY_TURN.containsKey(frozen.turnId())) {
            return null;
        }
        return frozen;
    }

    public static String locale() {
        // Nested/cold subscriptions own this immutable reference even after registry cleanup.
        Frozen frozen = boundExecution();
        return frozen == null ? AppLocale.ZH : frozen.locale();
    }

    /** Strong execution reference survives registry removal while a cancelled worker unwinds. */
    public static Frozen boundExecution() { return CURRENT.get(); }

    public static String productCode() {
        Frozen frozen = current();
        return frozen == null ? null : frozen.productCode();
    }

    /** 本轮请求携带的结构化产品代码列表（对比按钮传多个，购买动作传单个）。 */
    public static List<String> productCodes() {
        Frozen frozen = current();
        return frozen == null ? List.of() : frozen.productCodes();
    }

    public static Frozen get(String turnId) {
        return turnId == null ? null : BY_TURN.get(turnId);
    }

    /**
     * 同一会话恰好一笔在途轮次时可以回读。多笔在途时不猜测，避免串语言。
     */
    public static Frozen soleForSession(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        List<String> ids = BY_SESSION.get(sessionId);
        if (ids == null || ids.size() != 1) {
            return null;
        }
        return BY_TURN.get(ids.get(0));
    }

    public static void bindCurrent(Frozen frozen) {
        if (frozen == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(frozen);
        }
    }

    public static void close(String sessionId, String turnId) {
        CURRENT.remove();
        if (turnId != null) {
            BY_TURN.remove(turnId);
        }
        if (sessionId != null && turnId != null) {
            BY_SESSION.computeIfPresent(sessionId, (key, ids) -> {
                ids.remove(turnId);
                return ids.isEmpty() ? null : ids;
            });
        }
    }
}
