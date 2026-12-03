package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;

final class FeishuBaseV3Support {
    private FeishuBaseV3Support() {}

    static boolean supportsRecordRead(String grantedScopes) {
        if (grantedScopes == null) return false;
        for (String scope : grantedScopes.trim().split("[,\\s]+")) {
            if ("base:record:read".equals(scope)) return true;
        }
        return false;
    }

    static String recordListPath(String appToken, String tableId, int limit, int offset) {
        return "/open-apis/base/v3/bases/" + appToken + "/tables/" + tableId
                + "/records?limit=" + limit + "&offset=" + Math.max(0, offset);
    }

    static JsonNode normalizeRecordData(JsonNode root, int offset) {
        JsonNode data = root == null ? Json.obj() : root.path("data");
        JsonNode fields = data.path("fields");
        JsonNode rows = data.path("data");
        if (!fields.isArray() || !rows.isArray()) return data;

        ArrayNode items = Json.M.createArrayNode();
        JsonNode recordIds = data.path("record_id_list");
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            JsonNode row = rows.get(rowIndex);
            ObjectNode fieldsObject = Json.obj();
            if (row.isArray()) {
                for (int fieldIndex = 0; fieldIndex < fields.size(); fieldIndex++) {
                    String fieldName = fields.get(fieldIndex).asText("");
                    if (!fieldName.isBlank()) {
                        fieldsObject.set(fieldName, fieldIndex < row.size() ? row.get(fieldIndex) : Json.M.nullNode());
                    }
                }
            }
            ObjectNode item = Json.obj();
            item.put("record_id", recordIds.isArray() && rowIndex < recordIds.size() ? recordIds.get(rowIndex).asText("") : "");
            item.set("fields", fieldsObject);
            items.add(item);
        }

        ObjectNode normalized = data.deepCopy();
        normalized.set("items", items);
        normalized.put("total", items.size());
        if (data.path("has_more").asBoolean(false)) {
            normalized.put("page_token", String.valueOf(Math.max(0, offset) + items.size()));
        }
        return normalized;
    }
}
