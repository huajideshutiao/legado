// SPDX-License-Identifier: GPL-3.0-only
// 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d catvod/src/main/java/com/github/catvod/utils/RuntimeModule.java
package com.github.catvod.utils;

import com.github.catvod.runtime.RuntimePlugin;

import io.legado.app.help.compat.CompatModule;
import io.legado.app.help.compat.CompatPacks;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** 私有包的信任、冷启动代际及回收由 CompatPacks 管理；此类保留 CatVod Java ABI。 */
public enum RuntimeModule {

    PYTHON("python", "Python", "libchaquopy_java.so"),
    NODEJS("nodejs", "Node.js", "libnode.so"),
    QUICKJS("quickjs", "QuickJS", "libquickjs-wrapper.so");

    public final String id;
    public final String title;
    private final String library;
    private final External state = new External();

    private static final ClassLoader SPIDER_LOADER = new ClassLoader(RuntimeModule.class.getClassLoader()) {
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            RuntimeModule module = moduleForClass(name);
            return module == null ? super.loadClass(name, resolve) : module.entry(RuntimePlugin.class).getClass().getClassLoader().loadClass(name);
        }
    };

    RuntimeModule(String id, String title, String library) {
        this.id = id;
        this.title = title;
        this.library = library;
    }

    private CompatModule module() {
        return CompatModule.valueOf(name());
    }

    public boolean isInstalled() {
        return CompatPacks.INSTANCE.isActive(module());
    }

    public boolean isExternal() {
        return true;
    }

    public String getPackageName() {
        return "com.fongmi.runtime." + id;
    }

    public String getCompatibilityId() {
        return switch (this) {
            case PYTHON -> "catvod-python-plugin-v4";
            case NODEJS -> "catvod-nodejs-plugin-v3";
            case QUICKJS -> "fongmi-quickjs-ng-0.17-v13";
        };
    }

    public String getEntryClass() {
        return switch (this) {
            case PYTHON -> "com.fongmi.chaquo.RuntimeEntry";
            case NODEJS -> "com.fongmi.nodejs.RuntimeEntry";
            case QUICKJS -> "com.fongmi.quickjs.RuntimeEntry";
        };
    }

    public static ClassLoader getSpiderClassLoader() {
        return SPIDER_LOADER;
    }

    private static RuntimeModule moduleForClass(String name) {
        if (name.startsWith("com.fongmi.chaquo.") || name.startsWith("com.chaquo.python.")) return PYTHON;
        if (name.startsWith("com.fongmi.nodejs.")) return NODEJS;
        if (name.startsWith("com.fongmi.quickjs.") && !name.startsWith("com.fongmi.quickjs.host.")) return QUICKJS;
        return null;
    }

    public synchronized void require() {
        if (!isInstalled()) {
            CompatPacks.INSTANCE.request(module());
            throw new MissingException(this);
        }
        if (this == QUICKJS) throw new UnsupportedOperationException("This QuickJS package provides js.eval, not FongMi QuickJsRuntime.Session");
        try {
            getMetadata();
        } catch (IOException e) {
            throw new IllegalStateException("Invalid " + title + " module", e);
        }
    }

    public synchronized String requireRevision() throws IOException {
        require();
        if (isRestartRequired()) throw new RestartRequiredException(this);
        return CompatPacks.INSTANCE.directory(module()).getName();
    }

    public synchronized <T extends RuntimePlugin> T entry(Class<T> type, String revision) throws IOException {
        if (!requireRevision().equals(revision)) throw new IOException(title + " module changed during preparation");
        return entry(type);
    }

    public synchronized <T extends RuntimePlugin> T entry(Class<T> type) {
        require();
        if (state.entryFailure != null) throw state.entryFailure;
        try {
            if (state.entry == null) state.entry = createEntry(type);
            return type.cast(state.entry);
        } catch (ReflectiveOperationException | IOException | ClassCastException | LinkageError e) {
            Throwable cause = e instanceof InvocationTargetException wrapped ? wrapped.getTargetException() : e;
            state.entryFailure = new IllegalStateException("Unable to load " + title + " Java runtime; restart the app", cause);
            throw state.entryFailure;
        }
    }

    private <T extends RuntimePlugin> T createEntry(Class<T> type) throws ReflectiveOperationException, IOException {
        getMetadata();
        ClassLoader loader = CompatPacks.INSTANCE.classLoader(module());
        Class<?> implementation = Class.forName(getEntryClass(), true, loader);
        if (implementation.getClassLoader() != loader) throw new IOException("Runtime implementation is bundled in the host");
        return type.cast(implementation.getConstructor().newInstance());
    }

    public synchronized File prepare() throws IOException {
        require();
        return new File(nativeDirectory(getMetadata()), library);
    }

    public synchronized File getDirectory() throws IOException {
        require();
        Metadata metadata = getMetadata();
        return this == PYTHON ? metadata.directory : nativeDirectory(metadata);
    }

    /** 当前代际与旧代际的删除只能由 CompatPacks 在冷启动注册时执行。 */
    public synchronized void clean() throws IOException {
        require();
        getMetadata();
    }

    public synchronized void load() {
        throw new IllegalStateException("Java runtime must load its own native libraries");
    }

    /** loader 在私有 APK 的调用栈中执行 System.load，保持 JNI 所属的类加载器。 */
    public synchronized void load(Consumer<String> loader) {
        require();
        if (state.loadFailure != null) throw state.loadFailure;
        if (state.complete) return;
        try {
            Metadata metadata = getMetadata();
            File directory = nativeDirectory(metadata);
            for (String name : libraries()) {
                File file = new File(directory, name);
                loader.accept(file.getPath());
                if (name.equals(library)) state.loaded = file;
            }
            state.complete = true;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to load " + title, e);
        } catch (LinkageError e) {
            state.loadFailure = e;
            throw e;
        }
    }

    public synchronized boolean isRestartRequired() throws IOException {
        if (state.loadFailure != null || state.entryFailure != null) return true;
        if (CompatPacks.INSTANCE.restartRequired(module())) return true;
        return state.metadata != null && !state.metadata.archive.equals(CompatPacks.INSTANCE.archive(module()));
    }

    public synchronized File getLoadedFile() {
        return state.loaded;
    }

    public synchronized void recordLoaded(File file, Object owner) throws IOException {
        if (this != NODEJS) throw new IOException("Runtime does not run in a separate process");
        if (owner == null) throw new IOException("Invalid runtime owner");
        require();
        if (!file.equals(new File(nativeDirectory(getMetadata()), library))) throw new IOException("Invalid loaded runtime file");
        state.loaded = file;
        state.loadedOwner = owner;
    }

    public synchronized void recordStopped(Object owner) {
        if (this != NODEJS) throw new IllegalStateException("Runtime does not run in a separate process");
        if (owner == null || state.loadedOwner != owner) return;
        state.loaded = null;
        state.loadedOwner = null;
    }

    public synchronized String readAsset(String path) {
        require();
        try {
            Metadata metadata = getMetadata();
            String asset = "assets/" + path.replace("assets://", "");
            if (metadata.files.stream().noneMatch(payload -> payload.path.equals(asset))) throw new IOException("Runtime asset is not declared");
            try (ZipFile apk = new ZipFile(metadata.archive); InputStream input = apk.getInputStream(apk.getEntry(asset))) {
                return Path.readOrThrow(input);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read " + title + " runtime asset", e);
        }
    }

    private File nativeDirectory(Metadata metadata) {
        return new File(metadata.archive.getPath() + "!/lib/" + metadata.abi);
    }

    private Metadata getMetadata() throws IOException {
        if (state.metadata == null) state.metadata = readMetadata(CompatPacks.INSTANCE.archive(module()));
        return state.metadata;
    }

    private Metadata readMetadata(File file) throws IOException {
        try (ZipFile apk = new ZipFile(file)) {
            ZipEntry entry = apk.getEntry("assets/runtime.json");
            if (entry == null || entry.getSize() <= 0 || entry.getSize() > 64 * 1024) throw new IOException("Invalid runtime metadata");
            byte[] bytes;
            try (DataInputStream input = new DataInputStream(apk.getInputStream(entry))) {
                bytes = new byte[(int) entry.getSize()];
                input.readFully(bytes);
            }
            JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String target = CompatPacks.INSTANCE.getTarget();
            String abi = json.getString("abi");
            if (!target.equals("android-" + abi)) throw new IOException("Incompatible runtime ABI");
            if (!id.equals(json.getString("module")) || !getPackageName().equals(json.getString("packageName")) ||
                    json.getLong("versionCode") <= 0 || json.getString("versionName").trim().isEmpty() ||
                    !getCompatibilityId().equals(json.getString("compatibilityId")) ||
                    !getEntryClass().equals(json.getString("entryClass")) || !Integer.valueOf(1).equals(json.opt("javaApi")) ||
                    !("lib/" + abi + "/" + library).equals(json.getString("library")) ||
                    !(abi.equals("arm64-v8a") || abi.equals("armeabi-v7a"))) throw new IOException("Incompatible runtime metadata");
            List<Payload> files = readPayloads(json, abi);
            verifyDex(apk);
            for (Payload payload : files) verifyPayload(apk, abi, payload);
            File directory = CompatPacks.INSTANCE.directory(module());
            if (this == PYTHON) {
                for (Payload payload : files) {
                    if (!payload.path.startsWith("assets/")) continue;
                    File asset = new File(directory, payload.path.substring("assets/".length()));
                    if (asset.length() != payload.size) throw new IOException("Python asset is not prepared: " + payload.path);
                    try (InputStream input = new java.io.FileInputStream(asset)) {
                        if (!payload.sha256.equals(hash(input))) throw new IOException("Invalid prepared Python asset: " + payload.path);
                    }
                }
            }
            return new Metadata(file, directory, abi, Collections.unmodifiableList(new ArrayList<>(files)));
        } catch (JSONException e) {
            throw new IOException("Invalid runtime metadata", e);
        }
    }

    private List<Payload> readPayloads(JSONObject json, String abi) throws IOException, JSONException {
        var files = new ArrayList<Payload>();
        Payload primary = new Payload(json.getString("library"), json.getString("sha256"), json.getLong("size"));
        JSONArray entries = json.getJSONArray("files");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.getJSONObject(i);
            files.add(new Payload(item.getString("path"), item.getString("sha256"), item.getLong("size")));
        }
        if (files.isEmpty() || files.size() > 256 || !files.contains(primary)) throw new IOException("Invalid runtime payload list");
        var paths = new HashSet<String>();
        for (Payload payload : files) {
            if (!paths.add(payload.path) || !payload.sha256.matches("[0-9a-f]{64}") || payload.size <= 0 || payload.size > 128 * 1024 * 1024) throw new IOException("Invalid runtime payload metadata");
            if (payload.path.startsWith("lib/")) {
                String prefix = "lib/" + abi + "/";
                if (!payload.path.startsWith(prefix) || !Arrays.asList(libraries()).contains(payload.path.substring(prefix.length()))) throw new IOException("Invalid runtime library path");
            } else {
                String prefix = this == PYTHON ? "assets/chaquopy/" : "assets/nodejs/";
                if (!payload.path.startsWith(prefix) || payload.path.contains("..") || payload.path.contains("\\") || payload.path.contains("//") || payload.path.endsWith("/")) throw new IOException("Invalid runtime asset path");
            }
        }
        for (String name : libraries()) if (!paths.contains("lib/" + abi + "/" + name)) throw new IOException("Runtime library is missing");
        if (this == PYTHON) {
            String[] required = {"app.imy", "build.json", "bootstrap.imy", "stdlib-common.imy", "stdlib-" + abi + ".imy", "requirements-common.imy", "requirements-" + abi + ".imy", "cacert.pem"};
            for (String name : required) if (!paths.contains("assets/chaquopy/" + name)) throw new IOException("Python asset is missing: " + name);
        }
        if (this == NODEJS && !paths.contains("assets/nodejs/bootstrap.js")) throw new IOException("Node.js bootstrap is missing");
        return files;
    }

    private static void verifyDex(ZipFile apk) throws IOException {
        var files = new HashSet<String>();
        for (var entries = apk.entries(); entries.hasMoreElements();) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!name.endsWith(".dex")) continue;
            if (!name.matches("classes(?:[2-9]|1[0-6])?\\.dex") || !files.add(name) || entry.getSize() < 112 || entry.getSize() > 64 * 1024 * 1024) throw new IOException("Invalid runtime DEX");
            try (DataInputStream input = new DataInputStream(apk.getInputStream(entry))) {
                if (input.readInt() != 0x6465780a) throw new IOException("Invalid runtime DEX header");
            }
        }
        if (!files.contains("classes.dex")) throw new IOException("Java runtime DEX is missing");
    }

    private static void verifyPayload(ZipFile apk, String abi, Payload payload) throws IOException {
        ZipEntry entry = apk.getEntry(payload.path);
        if (entry == null || entry.getSize() != payload.size) throw new IOException("Invalid runtime payload size");
        if (payload.path.endsWith(".so")) {
            if (entry.getMethod() != ZipEntry.STORED) throw new IOException("Runtime libraries must be stored uncompressed");
            try (DataInputStream input = new DataInputStream(apk.getInputStream(entry))) {
                byte[] header = new byte[20];
                input.readFully(header);
                int machine = "arm64-v8a".equals(abi) ? 183 : 40;
                if (header[0] != 127 || header[1] != 'E' || header[2] != 'L' || header[3] != 'F' || header[4] != (machine == 183 ? 2 : 1) || header[5] != 1 || (header[18] & 255) != machine || header[19] != 0) throw new IOException("Invalid runtime ELF ABI");
            }
        }
        try (InputStream input = apk.getInputStream(entry)) {
            if (!payload.sha256.equals(hash(input))) throw new IOException("Invalid runtime payload digest");
        }
    }

    private String[] libraries() {
        if (this == NODEJS) return new String[]{"libnode.so", "libnodebridge.so"};
        if (this == PYTHON) return new String[]{"libcrypto_python.so", "libssl_python.so", "libsqlite3_python.so", "libcrypto_chaquopy.so", "libssl_chaquopy.so", "libsqlite3_chaquopy.so", "libpython3.10.so", "libpython3.so", "libchaquopy_java.so"};
        return new String[]{library};
    }

    private static String hash(InputStream input) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            StringBuilder value = new StringBuilder(64);
            for (byte b : digest.digest()) value.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
            return value.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("Unable to hash runtime library", e);
        }
    }

    private record Payload(String path, String sha256, long size) {}
    private record Metadata(File archive, File directory, String abi, List<Payload> files) {}
    private static class External {
        RuntimePlugin entry;
        RuntimeException entryFailure;
        Metadata metadata;
        Object loadedOwner;
        File loaded;
        LinkageError loadFailure;
        boolean complete;
    }

    public static final class RestartRequiredException extends IOException {
        private RestartRequiredException(RuntimeModule module) {
            super(module.title + " module requires a restart");
        }
    }

    public static class MissingException extends IllegalStateException {
        public final RuntimeModule module;
        public MissingException(RuntimeModule module) {
            super(module.title + " module is not installed");
            this.module = module;
        }
        public static MissingException find(Throwable error) {
            for (Throwable current = error; current != null; current = current.getCause()) if (current instanceof MissingException missing) return missing;
            return null;
        }
    }
}
