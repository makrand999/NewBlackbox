package top.niunaijun.blackbox.bridge;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

final class BridgeUiSelector {
    static final class NodeMeta {
        final String id;
        final String resourceId;
        final String text;
        final String description;
        final String className;
        final boolean clickable;
        final boolean enabled;
        final boolean visible;
        final int left;
        final int top;
        final int right;
        final int bottom;

        NodeMeta(String id, String resourceId, String text, String description, String className,
                 boolean clickable, boolean enabled, boolean visible,
                 int left, int top, int right, int bottom) {
            this.id = id;
            this.resourceId = resourceId == null ? "" : resourceId;
            this.text = text == null ? "" : text;
            this.description = description == null ? "" : description;
            this.className = className == null ? "" : className;
            this.clickable = clickable;
            this.enabled = enabled;
            this.visible = visible;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        int centerX() {
            return left + Math.max(0, right - left) / 2;
        }

        int centerY() {
            return top + Math.max(0, bottom - top) / 2;
        }
    }

    static final class SelectorSpec {
        final String nodeId;
        final String resourceId;
        final String text;
        final String textContains;
        final String description;
        final String descriptionContains;
        final String className;
        final Boolean clickable;
        final Boolean enabled;
        final int index;

        SelectorSpec(String nodeId, String resourceId, String text, String textContains,
                     String description, String descriptionContains, String className,
                     Boolean clickable, Boolean enabled, int index) {
            this.nodeId = nodeId;
            this.resourceId = resourceId;
            this.text = text;
            this.textContains = textContains;
            this.description = description;
            this.descriptionContains = descriptionContains;
            this.className = className;
            this.clickable = clickable;
            this.enabled = enabled;
            this.index = Math.max(0, index);
        }

        boolean hasCriteria() {
            return nodeId != null || resourceId != null || text != null || textContains != null
                    || description != null || descriptionContains != null || className != null
                    || clickable != null || enabled != null;
        }

        boolean matches(NodeMeta node) {
            if (node == null || !node.visible) return false;
            if (nodeId != null && !nodeId.equals(node.id)) return false;
            if (resourceId != null && !resourceId.equals(node.resourceId)) return false;
            if (text != null && !text.equals(node.text)) return false;
            if (textContains != null && !containsIgnoreCase(node.text, textContains)) return false;
            if (description != null && !description.equals(node.description)) return false;
            if (descriptionContains != null && !containsIgnoreCase(node.description, descriptionContains)) return false;
            if (className != null && !className.equals(node.className)) return false;
            if (clickable != null && clickable.booleanValue() != node.clickable) return false;
            if (enabled != null && enabled.booleanValue() != node.enabled) return false;
            return true;
        }

        NodeMeta findMatch(List<NodeMeta> nodes) {
            if (!hasCriteria() || nodes == null) return null;
            int seen = 0;
            for (NodeMeta node : nodes) {
                if (matches(node)) {
                    if (seen == index) return node;
                    seen++;
                }
            }
            return null;
        }
    }

    private BridgeUiSelector() {}

    static int normToPx(double norm, int extent) {
        if (!Double.isFinite(norm) || extent <= 1) return 0;
        double clamped = Math.max(0.0, Math.min(1.0, norm));
        int px = (int) Math.round(clamped * (extent - 1));
        return Math.max(0, Math.min(extent - 1, px));
    }

    static SelectorSpec fromJson(JSONObject obj) {
        if (obj == null) {
            return new SelectorSpec(null, null, null, null, null, null, null, null, null, 0);
        }
        return new SelectorSpec(
                optNullableString(obj, "node_id"),
                optNullableString(obj, "resource_id"),
                optNullableString(obj, "text"),
                optNullableString(obj, "text_contains"),
                optNullableString(obj, "description"),
                optNullableString(obj, "description_contains"),
                optNullableString(obj, "class_name"),
                optNullableBoolean(obj, "clickable"),
                optNullableBoolean(obj, "enabled"),
                Math.max(0, obj.optInt("index", 0))
        );
    }

    private static String optNullableString(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        Object val = obj.opt(key);
        return val instanceof String ? (String) val : null;
    }

    private static Boolean optNullableBoolean(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        Object val = obj.opt(key);
        return val instanceof Boolean ? (Boolean) val : null;
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        if (needle.isEmpty()) return true;
        if (haystack == null || haystack.isEmpty()) return false;
        return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }
}
