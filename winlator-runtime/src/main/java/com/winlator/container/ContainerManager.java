package com.winlator.container;

import android.content.Context;

import com.winlator.core.FileUtils;
import com.winlator.core.TarCompressorUtils;
import com.winlator.xenvironment.RootFS;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;

/** Minimal console-runtime container manager (no shortcuts, graphics or game profiles). */
public class ContainerManager {
    private final ArrayList<Container> containers = new ArrayList<>();
    private final File homeDir;
    private final Context context;
    private int maxContainerId = 0;

    public ContainerManager(Context context) {
        this.context = context;
        this.homeDir = new File(RootFS.find(context).getRootDir(), "home");
        loadContainers();
    }

    public Context getContext() {
        return context;
    }

    public ArrayList<Container> getContainers() {
        return containers;
    }

    public File getHomeDir() {
        return homeDir;
    }

    private void loadContainers() {
        containers.clear();
        maxContainerId = 0;
        File[] files = homeDir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.isDirectory() || !file.getName().startsWith(RootFS.USER + "-")) continue;
            String suffix = file.getName().substring((RootFS.USER + "-").length());
            int id;
            try {
                id = Integer.parseInt(suffix);
            }
            catch (NumberFormatException e) {
                continue;
            }
            Container container = new Container(id);
            container.setRootDir(file);
            File config = container.getConfigFile();
            if (config.isFile()) {
                try {
                    container.loadData(new JSONObject(FileUtils.readString(config)));
                }
                catch (Exception ignored) {}
            }
            containers.add(container);
            maxContainerId = Math.max(maxContainerId, id);
        }
        containers.sort((a, b) -> Integer.compare(a.id, b.id));
    }

    public Container createContainer(String name, File containerPatternFile) {
        return createContainer(name, containerPatternFile, null);
    }

    public Container createContainer(String name, File containerPatternFile, File commonDllsFile) {
        int id = maxContainerId + 1;
        File containerDir = new File(homeDir, RootFS.USER + "-" + id);
        if (!containerDir.mkdirs()) return null;
        if (containerPatternFile == null || !containerPatternFile.isFile()) {
            FileUtils.delete(containerDir);
            return null;
        }
        if (!TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, containerPatternFile, containerDir)) {
            FileUtils.delete(containerDir);
            return null;
        }
        if (commonDllsFile != null && commonDllsFile.isFile()) {
            try {
                JSONObject commonDlls = new JSONObject(FileUtils.readString(commonDllsFile));
                copyCommonDlls("x86_64-windows", "system32", commonDlls, containerDir);
                copyCommonDlls("i386-windows", "syswow64", commonDlls, containerDir);
            }
            catch (Exception e) {
                FileUtils.delete(containerDir);
                return null;
            }
        }
        Container container = new Container(id);
        container.setRootDir(containerDir);
        container.setName(name);
        container.saveData();
        maxContainerId = id;
        containers.add(container);
        return container;
    }

    private void copyCommonDlls(String srcName, String dstName, JSONObject commonDlls, File containerDir) throws Exception {
        File srcDir = new File(RootFS.find(context).getRootDir(), "/opt/wine/lib/wine/" + srcName);
        JSONArray dlnames = commonDlls.getJSONArray(dstName);
        for (int i = 0; i < dlnames.length(); i++) {
            String dlname = dlnames.getString(i);
            File dstFile = new File(containerDir, ".wine/drive_c/windows/" + dstName + "/" + dlname);
            dstFile.getParentFile().mkdirs();
            FileUtils.copy(new File(srcDir, dlname), dstFile);
        }
    }

    public void activateContainer(Container container) {
        if (container == null) return;
        File containerDir = new File(homeDir, RootFS.USER + "-" + container.id);
        container.setRootDir(containerDir);
        File linkFile = new File(homeDir, RootFS.USER);
        FileUtils.delete(linkFile);
        FileUtils.symlink(containerDir.getName(), linkFile.getPath());
    }

    public boolean removeContainer(Container container) {
        if (container == null) return false;
        boolean deleted = FileUtils.delete(container.getRootDir());
        if (deleted) containers.remove(container);
        return deleted;
    }
}
