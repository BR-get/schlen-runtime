package com.winlator.container;

import com.winlator.core.FileUtils;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;

/** Console Windows runtime container (Wine prefix + Box64 settings). */
public class Container {
    public static final String DEFAULT_ENV_VARS = "WINEDEBUG=-all";
    public final int id;
    private String name;
    private File rootDir;
    private String wineVersion = "wine-10.10-custom";
    private String envVars = DEFAULT_ENV_VARS;
    private String box64Preset = "PERFORMANCE";
    private String cpuList;
    private String cpuListWoW64;
    private JSONObject extraData;

    public Container(int id) {
        this.id = id;
        this.name = "WindowsRuntime-" + id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name != null && !name.trim().isEmpty() ? name.trim() : "WindowsRuntime-" + id;
    }

    public File getRootDir() {
        return rootDir;
    }

    public void setRootDir(File rootDir) {
        this.rootDir = rootDir;
    }

    public File getConfigFile() {
        return new File(rootDir, ".container");
    }

    public File getWinePrefixDir() {
        return new File(rootDir, ".wine");
    }

    public String getWineVersion() {
        return wineVersion;
    }

    public void setWineVersion(String wineVersion) {
        this.wineVersion = wineVersion != null && !wineVersion.isEmpty() ? wineVersion : "wine-10.10-custom";
    }

    public String getEnvVars() {
        return envVars;
    }

    public void setEnvVars(String envVars) {
        this.envVars = envVars != null ? envVars : "";
    }

    public String getBox64Preset() {
        return box64Preset;
    }

    public void setBox64Preset(String box64Preset) {
        this.box64Preset = box64Preset != null && !box64Preset.isEmpty() ? box64Preset : "PERFORMANCE";
    }

    public String getCPUList() {
        return cpuList;
    }

    public void setCPUList(String cpuList) {
        this.cpuList = cpuList != null && !cpuList.isEmpty() ? cpuList : null;
    }

    public String getCPUListWoW64() {
        return cpuListWoW64;
    }

    public void setCPUListWoW64(String cpuListWoW64) {
        this.cpuListWoW64 = cpuListWoW64 != null && !cpuListWoW64.isEmpty() ? cpuListWoW64 : null;
    }

    public void setExtraData(JSONObject extraData) {
        this.extraData = extraData;
    }

    public String getExtra(String name) {
        return getExtra(name, "");
    }

    public String getExtra(String name, String fallback) {
        try {
            return extraData != null && extraData.has(name) ? extraData.getString(name) : fallback;
        }
        catch (JSONException e) {
            return fallback;
        }
    }

    public void putExtra(String name, Object value) {
        if (extraData == null) extraData = new JSONObject();
        try {
            if (value != null) extraData.put(name, value);
            else extraData.remove(name);
        }
        catch (JSONException ignored) {}
    }

    public void loadData(JSONObject data) {
        if (data == null) return;
        setName(data.optString("name", name));
        setWineVersion(data.optString("wineVersion", wineVersion));
        setEnvVars(data.optString("envVars", envVars));
        setBox64Preset(data.optString("box64Preset", box64Preset));
        setCPUList(data.optString("cpuList", ""));
        setCPUListWoW64(data.optString("cpuListWoW64", ""));
        setExtraData(data.optJSONObject("extraData"));
    }

    public void saveData() {
        try {
            JSONObject data = new JSONObject();
            data.put("id", id);
            data.put("name", name);
            data.put("wineVersion", wineVersion);
            data.put("envVars", envVars);
            data.put("box64Preset", box64Preset);
            if (cpuList != null) data.put("cpuList", cpuList);
            if (cpuListWoW64 != null) data.put("cpuListWoW64", cpuListWoW64);
            if (extraData != null) data.put("extraData", extraData);
            FileUtils.writeString(getConfigFile(), data.toString());
        }
        catch (JSONException ignored) {}
    }
}
