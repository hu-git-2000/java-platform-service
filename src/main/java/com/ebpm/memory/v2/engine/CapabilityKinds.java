package com.ebpm.memory.v2.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 能力与来源类型的统一映射：来源读取、证明复核、工单指标与提交前所需能力均以此为唯一依据，
 * 避免预加载、检索、裁决、提交和历史回放各自维护一套口径。
 */
public final class CapabilityKinds {

    public static final String FLOW_READ = "flow.read";
    public static final String MEMORY_PROPOSE = "memory.propose";
    public static final String TICKETS_COUNT = "tickets.count";
    public static final String TICKETS_LIST = "tickets.list";

    private CapabilityKinds() {}

    /** 读取某类授权来源所需的能力；MESSAGE / RECEIPT 等本会话内部来源返回 null（无需额外能力）。 */
    public static String forSourceKind(String kind) {
        if (kind == null) {
            return null;
        }
        return switch (kind) {
            case "FLOW" -> FLOW_READ;
            case "PREFERENCE" -> "memory.preference.read";
            case "ALIAS" -> "memory.alias.read";
            case "EXPERIENCE" -> "memory.experience.read";
            case "ARCHIVE" -> "memory.archive.read";
            default -> null;
        };
    }

    /** 已落库证明（ProofDto）复核所需的能力，按证明字段与来源大类推断。 */
    public static String forProof(String sourceKind, String field) {
        if (field == null) {
            return null;
        }
        return switch (field) {
            case "FLOW_RULE", "FLOW_STAGES" -> FLOW_READ;
            case "PREFERENCE" -> "memory.preference.read";
            case "ALIAS" -> "memory.alias.read";
            case "EXPERIENCE_QUOTE" -> "memory.experience.read";
            case "MESSAGE_QUOTE" -> "MESSAGE".equals(sourceKind) ? null : "memory.archive.read";
            default -> null;
        };
    }

    public static String forTicketMetric(String metric) {
        return "COUNT".equals(metric) ? TICKETS_COUNT : TICKETS_LIST;
    }

    /** 保持 base 顺序，仅保留同时出现在 fresh 中的能力（只收窄、不扩权）。 */
    public static List<String> intersect(Collection<String> base, Collection<String> fresh) {
        List<String> out = new ArrayList<>();
        if (base == null || fresh == null) {
            return out;
        }
        for (String cap : base) {
            if (cap != null && fresh.contains(cap) && !out.contains(cap)) {
                out.add(cap);
            }
        }
        return out;
    }
}
