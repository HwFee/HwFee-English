package com.hwfee.english;

import org.json.JSONObject;

/** Small org.json helpers shared by native clients and plugins. */
final class JsonSupport {
    private JsonSupport() {}

    /** Android's org.json.JSONObject#optString returns literal "null" for JSON null values. */
    static String text(JSONObject object, String key) {
        return object == null || object.isNull(key) ? "" : object.optString(key, "");
    }
}
