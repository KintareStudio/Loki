package org.unmojang.loki.transformers;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

public class EssentialTransformer extends LokiTransformer {
    private static final String CONNECTION = "gg/essential/network/connectionmanager/Connection";
    private static final String CANDIDATES = "gg/essential/ice/CandidateManager";

    private final String endpoint;
    private final int turnPort;

    public EssentialTransformer(String endpoint, int turnPort) {
        this.endpoint = endpoint;
        this.turnPort = turnPort;
    }

    protected boolean matches(String name) {
        return CONNECTION.equals(name) || (turnPort != 3478 && CANDIDATES.equals(name));
    }

    protected int writerFlags(String name) {
        return ClassWriter.COMPUTE_MAXS;
    }

    protected boolean patch(ClassNode type, String name) {
        boolean connection = CONNECTION.equals(name);
        for (MethodNode method : type.methods) {
            if (!(connection ? "<clinit>" : "<init>").equals(method.name)) continue;
            for (AbstractInsnNode instruction : method.instructions) {
                if (!(instruction instanceof FieldInsnNode)) continue;
                FieldInsnNode field = (FieldInsnNode) instruction;
                if (!name.equals(field.owner)) continue;
                if (connection && field.getOpcode() == Opcodes.PUTSTATIC
                        && "CM_HOST_URI".equals(field.name) && "Ljava/net/URI;".equals(field.desc)) {
                    // Use the ALI URI after Essential's fallback, keeping its WSS connection and TLS setup.
                    InsnList replacement = new InsnList();
                    replacement.add(new InsnNode(Opcodes.POP));
                    replacement.add(new LdcInsnNode(endpoint));
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/net/URI", "create",
                            "(Ljava/lang/String;)Ljava/net/URI;", false));
                    method.instructions.insertBefore(field, replacement);
                    return true;
                }
                if (!connection && field.getOpcode() == Opcodes.PUTFIELD
                        && "turnServers".equals(field.name) && "Ljava/util/List;".equals(field.desc)) {
                    InsnList replacement = new InsnList();
                    replacement.add(new LdcInsnNode(turnPort));
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                            "org/unmojang/loki/hooks/EssentialHooks", "withTurnPort",
                            "(Ljava/util/List;I)Ljava/util/List;", false));
                    method.instructions.insertBefore(field, replacement);
                    return true;
                }
            }
        }
        return false;
    }
}
