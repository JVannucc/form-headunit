package com.formendurance.headunit.model

import org.json.JSONObject

/**
 * Text field, or null when the key is missing, blank, or JSON null.
 *
 * `JSONObject.optString` returns the four letters "null" for a JSON null, which then showed up
 * as an athlete, interval or workout literally named "null" (and would have been sent as the
 * emergency contact's name in a crash SOS).
 */
internal fun JSONObject.optTextOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

/** Text field with a fallback for missing, blank or JSON null values. */
internal fun JSONObject.optText(key: String, fallback: String): String = optTextOrNull(key) ?: fallback
