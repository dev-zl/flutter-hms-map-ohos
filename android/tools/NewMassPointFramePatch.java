import org.objectweb.asm.*;

import java.io.*;
import java.nio.file.*;
import java.util.zip.*;

/**
 * Apply to the project's 6.15.1.322 maps-basic AAR (including its existing density fix).
 * Run with ASM 9 on the classpath, passing input.aar and a distinct output.aar.
 * Only MapController.class changes. Leave the SDK's frame listener and snapshot hooks intact.
 */
public class NewMassPointFramePatch implements Opcodes {
    static final String OWNER = "com/huawei/map/MapController";
    static final String FIELD = "newMassPointFrame";
    static final String RUN = "drawNewMassPointFrame";

    public static void main(String[] args) throws IOException {
        byte[] jar = entry(Files.readAllBytes(Paths.get(args[0])), "classes.jar");
        byte[] original = entry(jar, OWNER + ".class");
        ClassReader cr = new ClassReader(original);
        ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
        int[] hooks = {0};
        cr.accept(new ClassVisitor(ASM9, cw) {
            @Override public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                if (FIELD.equals(name)) throw new IllegalArgumentException("AAR already contains the point hook");
                return super.visitField(access, name, desc, sig, value);
            }
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor method = super.visitMethod(access, name, desc, sig, ex);
                if (!name.equals("onDrawFrame") || !desc.equals("(Ljavax/microedition/khronos/opengles/GL10;)V")) return method;
                return new MethodVisitor(ASM9, method) {
                    @Override public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                        super.visitMethodInsn(opcode, owner, name, desc, itf);
                        if (OWNER.equals(owner) && "nativeRender".equals(name) && "(J)V".equals(desc)) {
                            hooks[0]++;
                            mv.visitVarInsn(ALOAD, 0);
                            mv.visitFieldInsn(GETFIELD, OWNER, FIELD, "Ljava/lang/Runnable;");
                            mv.visitMethodInsn(INVOKESTATIC, OWNER, RUN, "(Ljava/lang/Runnable;)V", false);
                        }
                    }
                };
            }
            @Override public void visitEnd() {
                if (hooks[0] != 1) throw new IllegalStateException("Unsupported map renderer");
                cv.visitField(ACC_PUBLIC | ACC_VOLATILE, FIELD, "Ljava/lang/Runnable;", null, null).visitEnd();
                MethodVisitor m = cv.visitMethod(ACC_PRIVATE | ACC_STATIC, RUN, "(Ljava/lang/Runnable;)V", null, null);
                m.visitCode();
                Label done = new Label();
                m.visitVarInsn(ALOAD, 0);
                m.visitJumpInsn(IFNULL, done);
                m.visitVarInsn(ALOAD, 0);
                m.visitMethodInsn(INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true);
                m.visitLabel(done);
                m.visitFrame(F_SAME, 0, null, 0, null);
                m.visitInsn(RETURN);
                m.visitMaxs(0, 0);
                m.visitEnd();
                super.visitEnd();
            }
        }, 0);
        byte[] updated = replace(jar, OWNER + ".class", cw.toByteArray());
        Files.write(Paths.get(args[1]), replace(Files.readAllBytes(Paths.get(args[0])), "classes.jar", updated));
    }

    private static byte[] entry(byte[] zip, String name) throws IOException {
        try (ZipInputStream input = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = input.getNextEntry()) != null; ) {
                if (name.equals(e.getName())) return input.readAllBytes();
            }
        }
        throw new FileNotFoundException(name);
    }

    private static byte[] replace(byte[] zip, String name, byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipInputStream input = new ZipInputStream(new ByteArrayInputStream(zip));
             ZipOutputStream output = new ZipOutputStream(bytes)) {
            for (ZipEntry e; (e = input.getNextEntry()) != null; ) {
                ZipEntry copy = new ZipEntry(e.getName());
                copy.setTime(e.getTime());
                output.putNextEntry(copy);
                if (name.equals(e.getName())) output.write(data); else input.transferTo(output);
                output.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
