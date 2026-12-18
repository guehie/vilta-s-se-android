import com.android.tools.smali.dexlib2.*;
import com.android.tools.smali.dexlib2.iface.*;
import com.android.tools.smali.dexlib2.immutable.*;
import com.android.tools.smali.dexlib2.immutable.instruction.*;
import com.android.tools.smali.dexlib2.immutable.reference.*;
import com.android.tools.smali.dexlib2.rewriter.*;
import java.io.File;
import java.util.List;
import static com.android.tools.smali.dexlib2.Opcode.*;

class BundleResources {
    // The Play edition consults the expansion downloader database. This edition
    // ships the same files in assets/ and uses the app's own local asset lookup.
    public static void main(String[] args) throws Exception {
        DexFile in = DexFileFactory.loadDexFile(new File(args[0]), null);
        String owner = "Lcom/freevisiontech/fvmobile/utils/LocalResourceManager;";
        var lookup = new ImmutableMethodReference(owner, "isFileExistOnAssets",
                List.of("Landroid/content/Context;", "Ljava/lang/String;"), "Z");
        if (in.getClasses().stream().filter(c -> c.getType().equals(owner)).count()!=1)
            throw new IllegalArgumentException("Expected FVShare 2.4.5 classes33.dex");
        var rewriter = new DexRewriter(new RewriterModule() {
            public Rewriter<Method> getMethodRewriter(Rewriters r) {
                return m -> {
                    if (!owner.equals(m.getDefiningClass()) || !"expansionFilesDelivered".equals(m.getName()))
                        return m;
                    var body = new ImmutableMethodImplementation(2, List.of(
                        new ImmutableInstruction31c(CONST_STRING_JUMBO,0,new ImmutableStringReference("help_zh300.pdf")),
                        new ImmutableInstruction35c(INVOKE_STATIC,2,1,0,0,0,0,lookup),
                        new ImmutableInstruction11x(MOVE_RESULT,0),
                        new ImmutableInstruction11x(RETURN,0)), null, null);
                    return new ImmutableMethod(owner, m.getName(), m.getParameters(), "Z", m.getAccessFlags(),
                            m.getAnnotations(), m.getHiddenApiRestrictions(), body);
                };
            }
        });
        DexFileFactory.writeDexFile(args[1], rewriter.getDexFileRewriter().rewrite(in));

        // This build has no INTERNET permission. Report the normal offline IOException
        // to OkHttp rather than letting Android raise SecurityException during DNS lookup.
        DexFile http = DexFileFactory.loadDexFile(new File(args[2]), null);
        String exception = "Ljava/net/UnknownHostException;";
        var offline = new DexRewriter(new RewriterModule() {
            public Rewriter<Method> getMethodRewriter(Rewriters r) {
                return m -> {
                    if (!m.getDefiningClass().equals("Lokhttp3/Dns$1;") || !m.getName().equals("lookup"))
                        return m;
                    var body = new ImmutableMethodImplementation(3, List.of(
                        new ImmutableInstruction21c(NEW_INSTANCE,0,new ImmutableTypeReference(exception)),
                        new ImmutableInstruction35c(INVOKE_DIRECT,2,0,2,0,0,0,
                            new ImmutableMethodReference(exception,"<init>",List.of("Ljava/lang/String;"),"V")),
                        new ImmutableInstruction11x(THROW,0)), null, null);
                    return new ImmutableMethod(m.getDefiningClass(),m.getName(),m.getParameters(),
                            m.getReturnType(),m.getAccessFlags(),m.getAnnotations(),m.getHiddenApiRestrictions(),body);
                };
            }
        });
        DexFileFactory.writeDexFile(args[3],offline.getDexFileRewriter().rewrite(http));
    }
}
