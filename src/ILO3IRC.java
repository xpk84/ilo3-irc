/*
 * ilo3-irc — native Java 8 host for the HP iLO 3 and iLO 4 console applet.
 * MIT licensed launcher; HP code is downloaded from the authenticated controller,
 * never bundled. See README for first-use trust and optional independent pin verification.
 */
import javax.swing.*;
import javax.swing.event.*;
import java.applet.*;
import java.awt.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.prefs.Preferences;
import java.util.regex.*;

public final class ILO3IRC {
    static final String VERSION = "1.3.0";
    private static final Preferences SETTINGS = Preferences.userRoot().node("io/github/xpk84/ilo3irc");

    public static void main(String[] args) {
        try {
            if(args.length>0 && "--language".equals(args[0])) {
                if(args.length<2)throw new IllegalArgumentException("Usage: --language en|ru|auto [HOST|OPTION]");
                Messages.configure(args[1]);
                args=Arrays.copyOfRange(args,2,args.length);
            }
            if (args.length==1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
                System.out.println("Usage: ilo3-irc.sh [--language en|ru|auto] [HOST]\n  --check: validate runtime/build (no GUI/network)\n  --version\n  --tls-check HOST SHA256 [--legacy-tls]: verify pinned HTTPS without login\nFirst connection asks to accept and remember the certificate (TOFU); an independently verified fingerprint is optional.");
                return;
            }
            if(args.length==1 && "--version".equals(args[0])) {System.out.println("ilo3-irc "+VERSION);return;}
            checkRuntime();
            if(args.length==1 && "--check".equals(args[0])) {System.out.println("ilo3-irc runtime/classes OK: Java "+System.getProperty("java.version")+", "+System.getProperty("os.arch"));return;}
            if(args.length>=1 && "--tls-check".equals(args[0])) {
                if(args.length<3 || args.length>4 || (args.length==4 && !"--legacy-tls".equals(args[3]))) throw new IllegalArgumentException("Usage: --tls-check HOST SHA256 [--legacy-tls]");
                SecureIlo transport=new SecureIlo(IloSupport.validateHost(args[1]),args[2],args.length==4);
                transport.get("/",1024*1024);
                System.out.println("Pinned HTTPS verification succeeded. No login was attempted.");return;
            }
            if(args.length>1 || (args.length==1 && args[0].startsWith("-"))) throw new IllegalArgumentException("Unknown arguments; use --help");
            String initial=args.length==1 ? IloSupport.validateHost(args[0]) : SETTINGS.get("lastHost","");
            KnownControllers registry=new KnownControllers(registryPath());
            migrateLegacyPin(registry,SETTINGS);
            ConnectionDialog.Request credentials=ConnectionDialog.open(registry,initial);
            if(credentials==null) {System.exit(0);return;}
            try { connect(credentials,registry); }
            finally { Arrays.fill(credentials.password,'\0'); }
        } catch(Exception ex) {
            String message=ex.getMessage();
            if(message==null || message.trim().isEmpty()) message=ex.getClass().getSimpleName();
            final String error=Messages.text("startup.error",message);
            System.err.println("[ilo3-irc] "+error);
            if(!GraphicsEnvironment.isHeadless()) {
                try { SwingUtilities.invokeAndWait(() -> {
                    Object[] options={Messages.text("ok")};
                    JOptionPane.showOptionDialog(null,error,"iLO 3/4 Console",JOptionPane.DEFAULT_OPTION,JOptionPane.ERROR_MESSAGE,null,options,options[0]);
                }); }
                catch(Exception ignored) { /* stderr remains available */ }
            }
            System.exit(2);
        }
    }

    static void checkRuntime() {
        if(!System.getProperty("java.specification.version","").equals("1.8")) throw new IllegalArgumentException("Java 8 is required; install a Java 8 JDK matching your Mac (ARM64 or Intel x86_64)");
        // Supported JVM architectures only. The source and app shell launchers
        // additionally require native slices and os.arch to match physical hardware.
        String arch=System.getProperty("os.arch","");
        if(System.getProperty("os.name","").equals("Mac OS X") &&
                !arch.equals("aarch64") && !arch.equals("arm64") && !arch.equals("x86_64") && !arch.equals("amd64")) {
            throw new IllegalArgumentException("This macOS launcher requires 64-bit Java 8 (ARM64 or Intel x86_64)");
        }
    }

    static Path registryPath() {
        String override=System.getProperty("ilo3.registry.path");
        return override==null ? Paths.get(System.getProperty("user.home"),"Library","Application Support","ilo3-irc","known-controllers.properties") : Paths.get(override);
    }

    // Eagerly populate the known last controller; every other host is imported lazily.
    // Never honor the old global done flag: hashed preferences also contain other pins.
    static void migrateLegacyPin(KnownControllers registry,Preferences settings) throws IOException {
        String oldHost=settings.get("lastHost","");
        if(!oldHost.isEmpty()) LegacyTrustMigration.migrate(registry,settings,oldHost);
    }

    // ConnectionDialog callback: invoke on the RAW host before observation/authorization.
    static void migrateLegacyPin(KnownControllers registry,String host) throws IOException {
        LegacyTrustMigration.migrate(registry,SETTINGS,host);
    }

    // Removal callback: persist the tombstone BEFORE registry.remove; abort on failure.
    static void forgetLegacyPin(String host) throws IOException {
        LegacyTrustMigration.forget(SETTINGS,host);
    }

    static String loginBody(String user,String password) {
        return "{\"method\":\"login\",\"user_login\":"+IloSupport.jsonString(user)+",\"password\":"+IloSupport.jsonString(password)+"}";
    }

    // Only trusted stage labels and the numeric status reach diagnostics, never
    // response bodies, redirect locations, request paths or session credentials.
    private static IOException httpFailure(String stage,SecureIlo.HttpFailure failure) {
        String status=Integer.toString(failure.status);
        String message;
        if ("login".equals(stage) && (failure.status==401 || failure.status==403))
            message=Messages.text("http.loginRejected",status);
        else {
            String key=failure.status>=300 && failure.status<400 ? "http.redirect" : "http.failed";
            message=Messages.text(key,Messages.text("http.stage."+stage),status);
        }
        return new IOException(message,failure);
    }

    private static void connect(ConnectionDialog.Request c,KnownControllers registry) throws Exception {
        KnownControllers.Entry trusted=registry.find(c.host);
        if(trusted==null || !trusted.fingerprint.equals(c.pin)) throw new IOException("Controller trust changed before login; reconnect and review the registry");
        SecureIlo transport=new SecureIlo(c.host,c.pin,c.legacy);
        String body=loginBody(c.user,new String(c.password));
        String response;
        try { response=new String(transport.postJson("/json/login_session",body),StandardCharsets.UTF_8); }
        catch (SecureIlo.HttpFailure ex) { throw httpFailure("login",ex); }
        finally { Arrays.fill(c.password,'\0'); body=null; }
        Matcher session=Pattern.compile("\"session_key\"\\s*:\\s*\"([0-9a-fA-F]{16,128})\"").matcher(response);
        if(!session.find()) throw new IOException("Login rejected or unexpected iLO response; check account permissions");
        String sessionKey=session.group(1);
        transport.setSessionCookie(sessionKey); // iLO 4 realm pages; iLO 3 ignores it
        registry.markConnected(c.host,c.pin,System.currentTimeMillis(),c.legacy);
        SETTINGS.put("lastHost",c.host);
        // Fetch applet metadata with authenticated TLS. Session response is never logged.
        String html;
        try { html=new String(transport.get("/html/java_irc.html",2*1024*1024),StandardCharsets.UTF_8); }
        catch (SecureIlo.HttpFailure ex) { throw httpFailure("page",ex); }
        String jarPath=IloSupport.jarPath(html);
        // Never reuse JARs downloaded by the old trust-all prototype or by another certificate.
        Path root=Paths.get(System.getProperty("user.home"),".cache","ilo3-irc","pinned-v1",c.pin.toLowerCase(Locale.ROOT));
        Path cached=IloSupport.cachedJar(root,c.host,jarPath,() -> {
            try { return transport.get(jarPath,16*1024*1024); }
            catch (SecureIlo.HttpFailure ex) { throw httpFailure("jar",ex); }
        });
        Map<String,String> params=IloSupport.parseAppletParams(html);
        params.put("RCINFO1",sessionKey);
        Matcher port=Pattern.compile("\"remote_port\"\\s*:\\s*(\\d+)").matcher(response);
        String browserPort=port.find() ? port.group(1) : params.get("INFO1");
        // Preserve browser's legacy auxiliary argument; applet discovers actual KVM rc_port itself.
        params.put("RCINFO6",browserPort==null || browserPort.isEmpty() ? "17988" : browserPort);
        transport.installAppletDefaults();
        URL jarUrl=cached.toUri().toURL();
        try(URLClassLoader loader=new URLClassLoader(new URL[]{jarUrl},ILO3IRC.class.getClassLoader())) {
            Thread.currentThread().setContextClassLoader(loader);
            Applet applet=(Applet)loader.loadClass("com.hp.ilo2.intgapp.intgapp").getDeclaredConstructor().newInstance();
            URL codeBase=new URL("https://"+c.host+"/html/");
            AppletContext context=appletContext(transport,codeBase,jarUrl);
            applet.setStub(new AppletStub() {
                public boolean isActive(){return true;}
                public URL getDocumentBase(){return codeBase;}
                public URL getCodeBase(){return codeBase;}
                public String getParameter(String name){return params.get(name);}
                public AppletContext getAppletContext(){return context;}
                public void appletResize(int w,int h){}
            });
            System.out.println("[ilo3-irc] Starting controller applet; its diagnostics may contain infrastructure details.");
            // Main is not Swing EDT. Keep blocking HP lifecycle off the event queue.
            applet.init();
            applet.start();
            java.lang.reflect.Field exit=applet.getClass().getField("exit");
            while(!exit.getBoolean(applet)) Thread.sleep(250);
            params.clear();
        }
        System.out.println("[ilo3-irc] Console closed.");
        System.exit(0); // HP applet may retain non-daemon native/UI threads after stop().
    }

    private static AppletContext appletContext(SecureIlo transport,URL origin,URL jar) {
        return new AppletContext() {
            public AudioClip getAudioClip(URL url){return null;}
            public Image getImage(URL url) {
                try {
                    byte[] bytes;
                    if((url.getProtocol().equals("https") || url.getProtocol().equals("http")) && url.getHost().equalsIgnoreCase(origin.getHost()) &&
                       (url.getPort()==-1 || url.getPort()==origin.getPort())) {
                        bytes=transport.get(url.getFile(),4*1024*1024);
                    } else if(url.toExternalForm().startsWith("jar:"+jar.toExternalForm()+"!/")) {
                        try(InputStream in=url.openStream();ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                            byte[] b=new byte[8192];int n;
                            while((n=in.read(b))!=-1){if(n>4*1024*1024-out.size())throw new IOException("Image too large");out.write(b,0,n);}
                            bytes=out.toByteArray();
                        }
                    } else throw new IOException("Image is outside trusted controller/applet");
                    return Toolkit.getDefaultToolkit().createImage(bytes);
                } catch(IOException ex) {System.err.println("[ilo3-irc] Applet image unavailable");return null;}
            }
            public Applet getApplet(String name){return null;}
            public Enumeration<Applet> getApplets(){return Collections.emptyEnumeration();}
            public void showDocument(URL url){}
            public void showDocument(URL url,String target){}
            public void showStatus(String status){} // Do not echo untrusted session-bearing messages.
            public void setStream(String key,InputStream stream){}
            public InputStream getStream(String key){return null;}
            public Iterator<String> getStreamKeys(){return Collections.emptyIterator();}
        };
    }
}
