package com.mobileagent.app.observability.trace;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.internal.edge.Edge;
import com.alibaba.cloud.ai.graph.internal.edge.EdgeValue;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 图定义注册表（0906 整合方案 P1-1）—— B-3 的解法。
 *
 * <p>图结构在 {@code StateGraph} 构建处静态已知；各 GraphConfig 在编译前把图对象
 * 注册进来（一行），运行时由 {@link GraphTraceLifecycleListener} 在 GRAPH_RUN span 上
 * 写入 governed 属性 {@code graph.definition}（JSON 快照，随 Run 存档——
 * 图改版不影响历史 Trace 的拓扑还原）。</p>
 *
 * <p>导出通过反射读取 alibaba graph-core 的内部 nodes/edges（公开类、私有字段），
 * 收敛在本类唯一出口；库升级只需改这里。条件边导出 {@code cond:{值:目标}}，
 * 值即注册时业务语义键（如 CONTINUE/WAIT）。</p>
 */
public final class GraphDefinitionRegistry {

    private static final int MAX_DEFINITION_CHARS = 8192;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, StateGraph> GRAPHS = new ConcurrentHashMap<>();
    private static final Map<String, Map<String, Object>> DEFINITIONS = new ConcurrentHashMap<>();

    private GraphDefinitionRegistry() {
    }

    /** 各 GraphConfig 在编译前调用：按图名注册 StateGraph 引用（导出延迟到运行时）。 */
    public static void register(String graphName, StateGraph graph) {
        if (graphName != null && !graphName.isBlank() && graph != null) {
            GRAPHS.put(graphName, graph);
            DEFINITIONS.put(graphName, export(graph));
        }
    }

    /** 公开只读注册表（替代运行时再反射 StateGraph 私有字段）。 */
    public static Map<String, Map<String, Object>> definitions() {
        return Map.copyOf(DEFINITIONS);
    }

    /** 运行时导出图定义 JSON；导出失败返回 null（前端降级执行链，不阻塞排障主链路）。 */
    public static String definitionJsonOf(String graphName) {
        StateGraph graph = graphName == null ? null : GRAPHS.get(graphName);
        Map<String, Object> cached = graphName == null ? null : DEFINITIONS.get(graphName);
        if (cached == null && graph == null) {
            return null;
        }
        try {
            String json = MAPPER.writeValueAsString(cached != null ? cached : export(graph));
            return json.length() > MAX_DEFINITION_CHARS ? json.substring(0, MAX_DEFINITION_CHARS) : json;
        } catch (Exception e) {
            return null;
        }
    }

    /** 便于测试与调试的同步导出。 */
    public static Map<String, Object> export(StateGraph graph) {
        try {
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("graphId", graph.getName());

            Object nodesBox = readField(graph, "nodes");
            Object edgesBox = readField(graph, "edges");

            List<Map<String, String>> nodes = new ArrayList<>();
            if (nodesBox != null) {
                for (Node node : (Iterable<Node>) readField(nodesBox, "elements")) {
                    Map<String, String> n = new LinkedHashMap<>();
                    n.put("id", node.id());
                    nodes.add(n);
                }
            }
            def.put("nodes", nodes);

            List<Map<String, Object>> edges = new ArrayList<>();
            if (edgesBox != null) {
                for (Edge edge : (Iterable<Edge>) readField(edgesBox, "elements")) {
                    for (EdgeValue value : edge.targets()) {
                        Map<String, Object> e = new LinkedHashMap<>();
                        e.put("from", edge.sourceId());
                        if (value.id() != null) {
                            e.put("to", value.id());
                        } else if (value.value() != null) {
                            e.put("cond", value.value().mappings());
                        } else {
                            continue;
                        }
                        edges.add(e);
                    }
                }
            }
            def.put("edges", edges);
            return def;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Object readField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
