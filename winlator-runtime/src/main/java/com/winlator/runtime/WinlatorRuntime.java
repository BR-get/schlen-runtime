package com.winlator.runtime;

import android.content.Context;
import android.os.Environment;

import com.winlator.box64.Box64Preset;
import com.winlator.box64.Box64PresetManager;
import com.winlator.container.Container;
import com.winlator.container.ContainerManager;
import com.winlator.core.Callback;
import com.winlator.core.EnvVars;
import com.winlator.core.FileUtils;
import com.winlator.core.ProcessHelper;
import com.winlator.core.TarCompressorUtils;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xenvironment.RootFS;
import com.winlator.xenvironment.XEnvironment;
import com.winlator.xenvironment.components.GuestProgramLauncherComponent;
import com.winlator.xenvironment.components.SysVSharedMemoryComponent;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;

/**
 * Console-only Windows runtime: glibc RootFS + Wine + Box64 WoW64 + Wine prefix.
 * Large runtime files are read from an external asset directory, never from the APK assets.
 */
public class WinlatorRuntime {
    public static final int ROOTFS_VERSION = 23;
    public static final String ASSET_ROOTFS = "rootfs.tzst";
    public static final String ASSET_ROOTFS_ST = "rootfs-st.tzst";
    public static final String ASSET_BOX64 = "box64-0.4.4.tzst";
    public static final String ASSET_BOX64_ST = "box64-0.4.4-st.tzst";
    public static final String ASSET_BOX64_RC = "default.box64rc";
    public static final String ASSET_CONTAINER_PATTERN = "container_pattern.tzst";

    private final Context context;
    private final RootFS rootFS;
    private final File assetDir;
    private XEnvironment environment;
    private XEnvironment consoleEnvironment;

    public WinlatorRuntime(Context context) {
        this(context, locateAssetDir(context.getApplicationContext()));
    }

    public WinlatorRuntime(Context context, File assetDir) {
        this.context = context.getApplicationContext();
        this.rootFS = RootFS.find(this.context);
        this.assetDir = assetDir;
    }

    private static File locateAssetDir(Context context) {
        File internal = new File(context.getFilesDir(), "winlator-assets");
        if (hasRequiredAssets(internal)) return internal;
        File external = context.getExternalFilesDir(null);
        if (external != null) {
            File externalDir = new File(external, "winlator-assets");
            if (hasRequiredAssets(externalDir)) return externalDir;
        }
        File sharedMedia = new File(Environment.getExternalStorageDirectory(), "Android/media/top.schlen.terminal/winlator-assets");
        if (hasRequiredAssets(sharedMedia)) return sharedMedia;
        if (external != null) return new File(external, "winlator-assets");
        return internal;
    }

    private static boolean hasRequiredAssets(File dir) {
        boolean rootfs = new File(dir, ASSET_ROOTFS_ST).isFile() || new File(dir, ASSET_ROOTFS).isFile();
        boolean box64 = new File(dir, ASSET_BOX64_ST).isFile() || new File(dir, ASSET_BOX64).isFile();
        return rootfs && box64;
    }

    private static File firstExisting(File first, File second) {
        return first.isFile() ? first : second;
    }

    public File getRootDir() {
        return rootFS.getRootDir();
    }

    public File getAssetDir() {
        return assetDir;
    }

    public boolean hasRequiredAssets() {
        return hasRequiredAssets(assetDir);
    }

    public boolean isPrepared() {
        return rootFS.isValid()
            && new File(getRootDir(), "usr/local/bin/box64").isFile()
            && new File(getRootDir(), rootFS.getWinePath() + "/bin/wine").isFile();
    }

    public String describeState() {
        StringBuilder sb = new StringBuilder();
        sb.append("assetDir: ").append(assetDir.getAbsolutePath()).append('\n');
        sb.append("assets: ").append(hasRequiredAssets() ? "present" : "missing").append('\n');
        sb.append("rootDir: ").append(getRootDir().getAbsolutePath()).append('\n');
        sb.append("prepared: ").append(isPrepared()).append('\n');
        if (isPrepared()) {
            sb.append("wine: ").append(new File(getRootDir(), rootFS.getWinePath() + "/bin/wine").getAbsolutePath()).append('\n');
            sb.append("box64: ").append(new File(getRootDir(), "usr/local/bin/box64").getAbsolutePath()).append('\n');
        }
        ContainerManager manager = new ContainerManager(context);
        ArrayList<Container> containers = manager.getContainers();
        sb.append("containers: ").append(containers.size());
        for (Container c : containers) sb.append("\n- #").append(c.id).append(' ').append(c.getName());
        return sb.toString();
    }

    public boolean prepareSystemFiles(Callback<String> log) {
        if (isPrepared()) {
            if (log != null) log.call("system files already prepared");
            return true;
        }
        File rootfsArchive = firstExisting(new File(assetDir, ASSET_ROOTFS_ST), new File(assetDir, ASSET_ROOTFS));
        File box64Archive = firstExisting(new File(assetDir, ASSET_BOX64_ST), new File(assetDir, ASSET_BOX64));
        File box64rc = new File(assetDir, ASSET_BOX64_RC);
        if (!rootfsArchive.isFile() || !box64Archive.isFile()) {
            if (log != null) log.call("missing runtime assets in " + assetDir);
            return false;
        }

        File rootDir = getRootDir();
        FileUtils.delete(rootDir);
        if (!rootDir.mkdirs()) {
            if (log != null) log.call("cannot create rootfs directory");
            return false;
        }

        if (log != null) log.call("extracting " + rootfsArchive.getName());
        if (!TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, rootfsArchive, rootDir)) {
            if (log != null) log.call("rootfs extraction failed");
            return false;
        }

        if (log != null) log.call("extracting " + box64Archive.getName());
        if (!TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD, box64Archive, rootDir)) {
            if (log != null) log.call("box64 extraction failed");
            return false;
        }
        File box64 = new File(rootDir, "usr/local/bin/box64");
        if (box64.isFile()) FileUtils.chmod(box64, 0755);

        if (box64rc.isFile()) {
            File targetRc = new File(rootDir, "etc/config.box64rc");
            targetRc.getParentFile().mkdirs();
            FileUtils.copy(box64rc, targetRc);
        }

        new File(rootDir, "tmp/shm").mkdirs();
        rootFS.createRFSVersionFile(ROOTFS_VERSION);
        File wine = new File(rootDir, rootFS.getWinePath() + "/bin/wine");
        if (wine.isFile()) FileUtils.chmod(wine, 0755);
        boolean ok = box64.isFile() && wine.isFile();
        if (log != null) log.call(ok ? "system files prepared" : "prepared with missing binaries");
        return ok;
    }

    public Container createContainer(String name) {
        if (!isPrepared()) return null;
        ContainerManager manager = new ContainerManager(context);
        return manager.createContainer(
            name,
            new File(assetDir, ASSET_CONTAINER_PATTERN),
            new File(assetDir, "common_dlls.json")
        );
    }

    public ArrayList<Container> listContainers() {
        return new ContainerManager(context).getContainers();
    }

    public void ensureContainer() {
        ArrayList<Container> containers = listContainers();
        if (containers.isEmpty() && isPrepared()) createContainer("Windows CLI");
    }

    public boolean launch(
        Container container,
        String guestExecutable,
        Callback<String> output,
        Callback<Integer> termination
    ) {
        if (!isPrepared() || container == null) return false;
        stop();

        ContainerManager manager = new ContainerManager(context);
        manager.activateContainer(container);
        rootFS.setWinePath("/opt/wine");

        XEnvironment env = new XEnvironment(context, rootFS);
        env.addComponent(new SysVSharedMemoryComponent(
            UnixSocketConfig.create(getRootDir().getPath(), UnixSocketConfig.SYSVSHM_SERVER_PATH)
        ));

        EnvVars envVars = new EnvVars(container.getEnvVars());
        envVars.put("WINEPREFIX", getRootDir() + RootFS.WINEPREFIX);
        if (!envVars.has("WINEDEBUG")) envVars.put("WINEDEBUG", "-all");
        if (!envVars.has("BOX64_NOBANNER")) envVars.put("BOX64_NOBANNER", "1");

        GuestProgramLauncherComponent guest = new GuestProgramLauncherComponent();
        guest.setBox64Preset(container.getBox64Preset());
        guest.setEnvVars(envVars);
        guest.setGuestExecutable(guestExecutable);
        guest.setTerminationCallback((status) -> {
            if (output != null) output.call("[process exited] status=" + status);
            stop();
            if (termination != null) termination.call(status);
        });

        if (output != null) {
            ProcessHelper.removeAllDebugCallbacks();
            ProcessHelper.addDebugCallback(output);
        }

        environment = env;
        env.addComponent(guest);
        env.startEnvironmentComponents();
        return true;
    }

    public void stop() {
        if (environment != null) {
            environment.stopEnvironmentComponents();
            environment = null;
        }
        closeConsole();
        ProcessHelper.removeAllDebugCallbacks();
    }

    /** Start SysVSHM and a pipe-backed interactive box64 + wine process (used by companion bridge). */
    public synchronized Process startProcess(Container container, String guestExecutable) throws IOException {
        if (!isPrepared() || container == null) return null;
        closeConsole();
        ContainerManager manager = new ContainerManager(context);
        manager.activateContainer(container);
        rootFS.setWinePath("/opt/wine");

        XEnvironment env = new XEnvironment(context, rootFS);
        env.addComponent(new SysVSharedMemoryComponent(
            UnixSocketConfig.create(getRootDir().getPath(), UnixSocketConfig.SYSVSHM_SERVER_PATH)
        ));
        env.startEnvironmentComponents();
        consoleEnvironment = env;

        File rootDir = getRootDir();
        EnvVars envVars = new EnvVars(container.getEnvVars());
        envVars.put("HOME", rootDir + RootFS.HOME_PATH);
        envVars.put("USER", RootFS.USER);
        envVars.put("TMPDIR", rootDir + "/tmp");
        envVars.put("PATH", rootDir + rootFS.getWinePath() + "/bin:" + rootDir + "/usr/local/bin:" + rootDir + "/usr/bin");
        envVars.put("LD_LIBRARY_PATH", rootFS.getLibDir().getPath());
        envVars.put("BOX64_LD_LIBRARY_PATH", rootDir + "/lib/x86_64-linux-gnu");
        envVars.put("ANDROID_SYSVSHM_SERVER", rootDir + UnixSocketConfig.SYSVSHM_SERVER_PATH);
        envVars.put("WINEPREFIX", rootDir + RootFS.WINEPREFIX);
        if (!envVars.has("WINEDEBUG")) envVars.put("WINEDEBUG", "-all");
        envVars.put("BOX64_NOBANNER", "1");
        envVars.put("BOX64_DYNAREC", "1");
        envVars.put("BOX64_DYNAREC_MISSING", "1");
        envVars.put("BOX64_UNITYPLAYER", "0");
        envVars.put("BOX64_DYNACACHE", "0");
        envVars.putAll(Box64PresetManager.getEnvVars(context, container.getBox64Preset()));
        envVars.put("BOX64_RCFILE", new File(rootDir, "/etc/config.box64rc").getPath());

        ProcessBuilder builder = new ProcessBuilder("/system/bin/sh", "-c",
            rootDir + "/usr/local/bin/box64 " + guestExecutable);
        builder.directory(rootDir);
        builder.redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        environment.clear();
        for (String item : envVars.toStringArray()) {
            int index = item.indexOf('=');
            if (index > 0) environment.put(item.substring(0, index), item.substring(index + 1));
        }
        return builder.start();
    }

    /** Start SysVSHM and build an environment-prefixed box64 + wine command for ST PTY. */
    public synchronized String openConsoleCommand(Container container, String guestExecutable) {
        if (!isPrepared() || container == null) return null;
        closeConsole();
        ContainerManager manager = new ContainerManager(context);
        manager.activateContainer(container);
        rootFS.setWinePath("/opt/wine");

        XEnvironment env = new XEnvironment(context, rootFS);
        env.addComponent(new SysVSharedMemoryComponent(
            UnixSocketConfig.create(getRootDir().getPath(), UnixSocketConfig.SYSVSHM_SERVER_PATH)
        ));
        env.startEnvironmentComponents();
        consoleEnvironment = env;

        File rootDir = getRootDir();
        EnvVars envVars = new EnvVars(container.getEnvVars());
        envVars.put("HOME", rootDir + RootFS.HOME_PATH);
        envVars.put("USER", RootFS.USER);
        envVars.put("TMPDIR", rootDir + "/tmp");
        envVars.put("PATH", rootDir + rootFS.getWinePath() + "/bin:" + rootDir + "/usr/local/bin:" + rootDir + "/usr/bin");
        envVars.put("LD_LIBRARY_PATH", rootFS.getLibDir().getPath());
        envVars.put("BOX64_LD_LIBRARY_PATH", rootDir + "/lib/x86_64-linux-gnu");
        envVars.put("ANDROID_SYSVSHM_SERVER", rootDir + UnixSocketConfig.SYSVSHM_SERVER_PATH);
        envVars.put("WINEPREFIX", rootDir + RootFS.WINEPREFIX);
        if (!envVars.has("WINEDEBUG")) envVars.put("WINEDEBUG", "-all");
        envVars.put("BOX64_NOBANNER", "1");
        envVars.put("BOX64_DYNAREC", "1");
        envVars.put("BOX64_DYNAREC_MISSING", "1");
        envVars.put("BOX64_UNITYPLAYER", "0");
        envVars.put("BOX64_DYNACACHE", "0");
        envVars.putAll(Box64PresetManager.getEnvVars(context, container.getBox64Preset()));
        envVars.put("BOX64_RCFILE", new File(rootDir, "/etc/config.box64rc").getPath());
        return envVars.toEscapedString() + " " + rootDir + "/usr/local/bin/box64 " + guestExecutable;
    }

    public synchronized void closeConsole() {
        if (consoleEnvironment != null) {
            consoleEnvironment.stopEnvironmentComponents();
            consoleEnvironment = null;
        }
    }
}
