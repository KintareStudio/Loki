package org.unmojang.loki.transformers;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

public final class EssentialTextureTransformer extends LokiTransformer {
    private static final String DOWNLOAD = "gg/essential/network/connectionmanager/cosmetics/AssetLoader$Download";
    private static final String HOOKS = "org/unmojang/loki/hooks/EssentialHooks";

    private final String textureBase;

    public EssentialTextureTransformer(String textureBase) {
        this.textureBase = textureBase;
    }

    @Override
    protected boolean matches(String name) {
        return DOWNLOAD.equals(name);
    }

    @Override
    protected int writerFlags(String name) {
        return ClassWriter.COMPUTE_MAXS;
    }

    @Override
    protected boolean patch(ClassNode type, String name) {
        for (MethodNode method : type.methods) {
            if (!"run".equals(method.name) || !"()V".equals(method.desc)) continue;
            for (AbstractInsnNode instruction : method.instructions) {
                if (!(instruction instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) instruction;
                String builder = call.owner;
                if (!builder.endsWith("okhttp3/Request$Builder") || !"url".equals(call.name)
                        || !("(Ljava/lang/String;)L" + builder + ";").equals(call.desc)) continue;

                // Essential rebuilds texture URLs with Mojang's host even for Kintare skins.
                InsnList hook = new InsnList();
                hook.add(new LdcInsnNode(textureBase));
                hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "textureUrl",
                        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false));
                method.instructions.insertBefore(call, hook);
                return true;
            }
        }
        return false;
    }
}
