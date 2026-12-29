package com.ryanmichalak.intercooler.mixin.voxyserver;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;

/**
 * Applies the VoxyServer mixins only if VoxyServer is installed and its importer is the one they
 * were written for, so that another VoxyServer version costs the import but never the start.
 */
public final class VoxyServerMixinPlugin implements IMixinConfigPlugin {

    private static final Logger LOGGER = LoggerFactory.getLogger("intercooler");
    private static final String PKG = "com/dripps/voxyserver/server/";

    private static volatile boolean active;

    public static boolean isActive() {
        return active;
    }

    @Override
    public void onLoad(String mixinPackage) {
        var mod = FabricLoader.getInstance().getModContainer("voxyserver");
        if (mod.isEmpty()) return;
        String version = mod.get().getMetadata().getVersion().getFriendlyString();
        active = fits();
        if (active) {
            LOGGER.info("[Intercooler] VoxyServer {} found: /voxyserver import existing reads Intercooler worlds.", version);
        } else {
            LOGGER.warn("[Intercooler] VoxyServer {} found, but its import works differently from the versions Intercooler "
                    + "knows (1.2.5). LODs are still made as chunks load; /voxyserver import existing will not find "
                    + "Intercooler regions.", version);
        }
    }

    private static boolean fits() {
        ClassNode importer = read(PKG + "ResumableWorldImporter");
        ClassNode fingerprint = read(PKG + "RegionImportCheckpoint$Fingerprint");
        ClassNode storage = read(PKG + "ImportSectionStorage");
        if (importer == null || fingerprint == null || storage == null) return false;
        String update = "Lme/cortex/voxy/commonImpl/importers/IDataImporter$IUpdateCallback;";
        String store = "L" + PKG + "ImportSectionStorage;";
        return importer.fields.stream().anyMatch(f -> f.name.equals("level") && f.desc.equals("Lnet/minecraft/server/level/ServerLevel;"))
                && importer.fields.stream().anyMatch(f -> f.name.equals("cancelled") && f.desc.equals("Z"))
                && importer.fields.stream().anyMatch(f -> f.name.equals("chunks") && f.desc.equals("I"))
                && calls(method(importer, "run", "(" + update + ")V"), "java/nio/file/Files", "list")
                && method(importer, "importRegion", "(Ljava/nio/file/Path;Ljava/util/Map;" + update + store + ")V") != null
                && method(importer, "importChunk", "(Lnet/minecraft/nbt/CompoundTag;II" + store + ")Z") != null
                && calls(method(fingerprint, "read", "(Ljava/nio/file/Path;)L" + PKG + "RegionImportCheckpoint$Fingerprint;"),
                        "java/nio/file/attribute/BasicFileAttributes", "size")
                && method(storage, "beginImport", "()V") != null
                && method(storage, "saveImport", "(Z)V") != null
                && storage.fields.stream().anyMatch(f -> f.name.equals("importing") && f.desc.equals("Ljava/lang/ThreadLocal;"))
                && method(storage, "endImport", "()V") != null;
    }

    private static ClassNode read(String name) {
        try (InputStream in = VoxyServerMixinPlugin.class.getClassLoader().getResourceAsStream(name + ".class")) {
            if (in == null) return null;
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static MethodNode method(ClassNode owner, String name, String desc) {
        for (MethodNode m : owner.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        return null;
    }

    private static boolean calls(MethodNode method, String owner, String name) {
        if (method == null) return false;
        for (AbstractInsnNode i : method.instructions) {
            if (i instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)) return true;
        }
        return false;
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String target, String mixin) { return active; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
