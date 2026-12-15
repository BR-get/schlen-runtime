// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.runtime.api.AssetArtifact
import top.schlen.terminal.runtime.api.AssetGroup
import top.schlen.terminal.runtime.api.AssetManifest
import top.schlen.terminal.runtime.api.AssetManifestValidator

object AssetManifestParser {
    fun parse(json: String): AssetManifest {
        val root = JSONObject(json)
        val groupsArray = root.getJSONArray("groups")
        val groups = (0 until groupsArray.length()).map { index ->
            parseGroup(groupsArray.getJSONObject(index))
        }
        val manifest = AssetManifest(
            schemaVersion = root.getInt("schemaVersion"),
            assetSetVersion = root.getString("assetSetVersion"),
            releaseTag = root.getString("releaseTag"),
            createdAt = root.getString("createdAt"),
            baseUrl = root.getString("baseUrl"),
            licenseNotice = root.getString("licenseNotice"),
            groups = groups,
            mirrorPrefixes = stringList(root.optJSONArray("mirrorPrefixes")),
        )
        val errors = AssetManifestValidator.validate(manifest)
        require(errors.isEmpty()) { "invalid asset manifest: ${errors.joinToString("; ")}" }
        return manifest
    }

    private fun parseGroup(obj: JSONObject): AssetGroup {
        val artifactsArray = obj.getJSONArray("artifacts")
        return AssetGroup(
            id = obj.getString("id"),
            engine = obj.getString("engine"),
            runtimeTargets = stringList(obj.getJSONArray("runtimeTargets")),
            version = obj.getString("version"),
            description = obj.optString("description", ""),
            artifacts = (0 until artifactsArray.length()).map { index ->
                parseArtifact(artifactsArray.getJSONObject(index))
            },
        )
    }

    private fun parseArtifact(obj: JSONObject): AssetArtifact = AssetArtifact(
        id = obj.getString("id"),
        fileName = obj.getString("fileName"),
        url = obj.getString("url"),
        sha256 = obj.getString("sha256"),
        sizeBytes = obj.getLong("sizeBytes"),
        license = obj.getString("license"),
        licenseFile = obj.getString("licenseFile"),
        sourceUrl = obj.getString("sourceUrl"),
        installPath = obj.getString("installPath"),
        description = obj.optString("description", ""),
        dependencies = stringList(obj.optJSONArray("dependencies")),
    )

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.getString(it) }
    }
}
