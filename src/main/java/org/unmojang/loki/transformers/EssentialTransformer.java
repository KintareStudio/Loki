package org.unmojang.loki.transformers;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

public class EssentialTransformer extends LokiTransformer {
    private static final String CONNECTION = "gg/essential/network/connectionmanager/Connection";
    private static final String CANDIDATES = "gg/essential/ice/CandidateManager";
    private static final String ICE = "gg/essential/network/connectionmanager/ice/IceManagerImpl";
    private static final String STUN = "gg/essential/ice/stun/StunSocket";
    private static final String TURN = "org/unmojang/loki/hooks/EssentialTurn";
    private static final String TRANSPORT = TURN + "$Transport";

    private final String endpoint;
    private final int turnPort;
    private final boolean signalingTurn;

    public EssentialTransformer(String endpoint, int turnPort) {
        this(endpoint, turnPort, false);
    }

    public EssentialTransformer(String endpoint, int turnPort, boolean signalingTurn) {
        this.endpoint = endpoint;
        this.turnPort = turnPort;
        this.signalingTurn = signalingTurn;
    }

    protected boolean matches(String name) {
        return CONNECTION.equals(name) || ((signalingTurn || turnPort != 3478) && CANDIDATES.equals(name))
                || (signalingTurn && (ICE.equals(name) || STUN.equals(name) || name.startsWith(STUN + "$")));
    }

    protected int writerFlags(String name) {
        return ClassWriter.COMPUTE_MAXS;
    }

    protected boolean patch(ClassNode type, String name) {
        if (ICE.equals(name)) return prepareIce(type);
        if (STUN.equals(name) || name.startsWith(STUN + "$")) return wrapDatagrams(type);
        boolean connection = CONNECTION.equals(name);
        boolean changed = connection && signalingTurn && wrapConnection(type);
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
                    if (signalingTurn) {
                        replacement.add(new InsnNode(Opcodes.POP));
                        replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TURN, "servers", "()Ljava/util/List;", false));
                    } else {
                        replacement.add(new LdcInsnNode(turnPort));
                        replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
                                "org/unmojang/loki/hooks/EssentialHooks", "withTurnPort",
                                "(Ljava/util/List;I)Ljava/util/List;", false));
                    }
                    method.instructions.insertBefore(field, replacement);
                    return true;
                }
            }
        }
        return changed;
    }

    private boolean wrapConnection(ClassNode type) {
        MethodNode open = null, close = null, receive = null;
        for (MethodNode method : type.methods) {
            if ("onOpen".equals(method.name) && method.desc.endsWith("/ServerHandshake;)V")) open = method;
            if ("onClosingOrClosed".equals(method.name) && "(ILjava/lang/String;Z)V".equals(method.desc)) close = method;
            if ("onMessage".equals(method.name) && "(Ljava/nio/ByteBuffer;)V".equals(method.desc)) receive = method;
        }
        if (open == null || close == null || receive == null) return false;
        type.interfaces.add(TRANSPORT); // WebSocketClient already implements the public send(byte[]) method.
        lifecycle(open, "opened");
        lifecycle(close, "closed");
        LabelNode nativeHandler = new LabelNode();
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new VarInsnNode(Opcodes.ALOAD, 1));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TURN, "receive",
                "(L" + TRANSPORT + ";Ljava/nio/ByteBuffer;)Z", false));
        hook.add(new JumpInsnNode(Opcodes.IFEQ, nativeHandler));
        hook.add(new InsnNode(Opcodes.RETURN));
        hook.add(nativeHandler);
        hook.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        receive.instructions.insert(hook);
        return true;
    }

    private void lifecycle(MethodNode method, String hookName) {
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TURN, hookName, "(L" + TRANSPORT + ";)V", false));
        method.instructions.insert(hook);
    }

    private boolean prepareIce(ClassNode type) {
        for (MethodNode method : type.methods) {
            Type[] arguments = Type.getArgumentTypes(method.desc);
            if (!"createIceConnection".equals(method.name) || arguments.length != 4
                    || !"Ljava/util/UUID;".equals(arguments[1].getDescriptor())) continue;
            InsnList hook = new InsnList();
            hook.add(new VarInsnNode(Opcodes.ALOAD, 2));
            hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, TURN, "prepare", "(Ljava/util/UUID;)V", false));
            method.instructions.insert(hook);
            return true;
        }
        return false;
    }

    private boolean wrapDatagrams(ClassNode type) {
        boolean changed = false;
        for (MethodNode method : type.methods) {
            for (AbstractInsnNode instruction : method.instructions) {
                if (!(instruction instanceof MethodInsnNode)) continue;
                MethodInsnNode call = (MethodInsnNode) instruction;
                if (!"java/net/DatagramSocket".equals(call.owner) || !"(Ljava/net/DatagramPacket;)V".equals(call.desc)
                        || !("send".equals(call.name) || "receive".equals(call.name))) continue;
                call.setOpcode(Opcodes.INVOKESTATIC);
                call.owner = "org/unmojang/loki/hooks/TurnDatagrams";
                call.desc = "(Ljava/net/DatagramSocket;Ljava/net/DatagramPacket;)V";
                changed = true;
            }
        }
        return changed;
    }
}
