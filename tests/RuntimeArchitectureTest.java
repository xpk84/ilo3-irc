import java.util.*;

/** Policy tests using synthetic JVM properties, not native Intel hardware execution. */
public final class RuntimeArchitectureTest {
    public static void main(String[] args) {
        String os=System.getProperty("os.name"), arch=System.getProperty("os.arch"), version=System.getProperty("java.specification.version");
        int passed=0;
        try {
            System.setProperty("os.name","Mac OS X");
            System.setProperty("java.specification.version","1.8");
            for(String supported:new String[]{"aarch64","arm64","x86_64","amd64"}) {
                System.setProperty("os.arch",supported);
                try { ILO3IRC.checkRuntime(); }
                catch(IllegalArgumentException ex) { throw new AssertionError("Supported macOS Java 8 architecture rejected: "+supported,ex); }
                passed++;System.out.println("PASS supported JVM architecture "+supported+" (synthetic property)");
            }
            for(String unsupported:new String[]{"x86","i386","arm","ppc64",""}) {
                System.setProperty("os.arch",unsupported);
                try { ILO3IRC.checkRuntime(); throw new AssertionError("Unsupported architecture accepted: "+unsupported); }
                catch(IllegalArgumentException expected) { passed++; }
            }
            for(String supported:new String[]{"aarch64","amd64"}) {
                System.setProperty("os.arch",supported);System.setProperty("java.specification.version","17");
                try { ILO3IRC.checkRuntime(); throw new AssertionError("Non-Java8 accepted: "+supported); }
                catch(IllegalArgumentException expected) { passed++; }
            }
        } finally {
            restore("os.name",os);restore("os.arch",arch);restore("java.specification.version",version);
        }
        System.out.println("RUNTIME ARCHITECTURE POLICY: "+passed+" PASS; physical host matching is enforced by shell launchers");
    }
    private static void restore(String key,String value) {
        if(value==null)System.clearProperty(key);else System.setProperty(key,value);
    }
}
