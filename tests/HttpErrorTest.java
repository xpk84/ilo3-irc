import com.sun.net.httpserver.*;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real launcher connection stages; synthetic replies, loopback and isolated state only. */
public final class HttpErrorTest {
    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
    private static String expected(String language, int stage, int status) {
        boolean ru="ru".equals(language);
        if (stage==0 && (status==401 || status==403))
            return ru ? "iLO отклонил вход (HTTP "+status+"). Проверьте логин, пароль и права учётной записи."
                      : "iLO rejected the login (HTTP "+status+"). Check your username, password and account permissions.";
        String[] names=ru ? new String[]{"Вход", "Получение страницы консоли", "Загрузка JAR консоли"}
                          : new String[]{"Login", "Fetching the console page", "Downloading the console JAR"};
        if (status>=300 && status<400)
            return ru ? names[stage]+": iLO вернул перенаправление (HTTP "+status+"). Переход по нему заблокирован."
                      : names[stage]+": iLO returned a redirect (HTTP "+status+"). Following it is blocked.";
        return ru ? names[stage]+": iLO вернул HTTP "+status+"."
                  : names[stage]+": iLO returned HTTP "+status+".";
    }
    public static void main(String[] args) throws Exception {
        KeyStore store=KeyStore.getInstance("JKS");
        try (InputStream in=Files.newInputStream(Paths.get(args[0]))) { store.load(in,"test-only".toCharArray()); }
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(store,"test-only".toCharArray());
        SSLContext ssl=SSLContext.getInstance("TLS"); ssl.init(km.getKeyManagers(),null,null);
        X509Certificate cert=(X509Certificate)store.getCertificate("server");
        StringBuilder pinText=new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(cert.getEncoded())) pinText.append(String.format("%02X",b & 255));
        String pin=pinText.toString();
        AtomicInteger failStage=new AtomicInteger(), status=new AtomicInteger(403), redirected=new AtomicInteger();
        AtomicInteger[] hits={new AtomicInteger(),new AtomicInteger(),new AtomicInteger()};
        HttpsServer server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.createContext("/ok", x -> {
            byte[] data="fixture-ok".getBytes("UTF-8"); x.sendResponseHeaders(200,data.length);
            try (OutputStream out=x.getResponseBody()) { out.write(data); }
        });
        server.createContext("/must-not-follow", x -> { redirected.incrementAndGet(); x.sendResponseHeaders(200,-1); x.close(); });
        String[] paths={"/json/login_session","/html/java_irc.html","/html/intgapp3_999.jar"};
        for (int i=0;i<paths.length;i++) {
            final int step=i;
            server.createContext(paths[i], x -> {
                hits[step].incrementAndGet();
                try (InputStream in=x.getRequestBody()) { while(in.read()!=-1) {} }
                int code=step==failStage.get() ? status.get() : 200;
                String body=step==failStage.get() ? "synthetic-response-secret-marker"
                    : step==0 ? "{\"session_key\":\"0011223344556677\"}"
                    : "<applet archive='/html/intgapp3_999.jar'></applet>";
                if (code>=300 && code<400) x.getResponseHeaders().set("Location","/must-not-follow?synthetic-location-secret-marker");
                byte[] bytes=body.getBytes("UTF-8"); x.sendResponseHeaders(code,bytes.length);
                try (OutputStream out=x.getResponseBody()) { out.write(bytes); }
            });
        }
        server.start();
        try {
            String host="127.0.0.1:"+server.getAddress().getPort();
            SecureIlo transport=new SecureIlo(host,pin,false);
            check("fixture-ok".equals(new String(transport.get("/ok",4096),"UTF-8")),"valid pinned request succeeds");
            Method connect=ILO3IRC.class.getDeclaredMethod("connect",ConnectionDialog.Request.class,KnownControllers.class);
            connect.setAccessible(true);
            Locale initial=Locale.getDefault(),display=Locale.getDefault(Locale.Category.DISPLAY),format=Locale.getDefault(Locale.Category.FORMAT);
            int cases=0; List<String> failures=new ArrayList<>();
            for (String language : new String[]{"en","ru"}) for (int stage=0;stage<3;stage++) for (int code : new int[]{403,401,404,500,302,307}) {
                cases++; failStage.set(stage); status.set(code); for (AtomicInteger count : hits) count.set(0);
                KnownControllers registry=new KnownControllers(Paths.get(args[1],"case-"+cases,"known.properties"));
                registry.accept(host,"fixture",pin,"fixture","fixture",0,Long.MAX_VALUE,false,1);
                Messages.configure(language);
                char[] password="synthetic-password-marker".toCharArray();
                Exception failure=null;
                try { connect.invoke(null,new ConnectionDialog.Request(host,"synthetic-user-marker",password,pin,false),registry); }
                catch (InvocationTargetException ex) {
                    check(ex.getCause() instanceof IOException,"HTTP failure propagates as IOException (stage="+stage+", code="+code+"): "+ex.getCause());
                    failure=(Exception)ex.getCause();
                }
                check(failure!=null,"request must fail at stage "+stage);
                for (int j=0;j<3;j++) check(hits[j].get()==(j<=stage ? 1 : 0),"exactly one request per reached stage; no retries or later requests");
                for (char c : password) check(c=='\0',"password array cleared");
                check(redirected.get()==0,"redirects never followed");
                check((registry.find(host).lastConnected>0)==(stage>0),"login rejection does not record successful login");
                String message=failure.getMessage();
                StringWriter trace=new StringWriter(); failure.printStackTrace(new PrintWriter(trace));
                for (String secret : new String[]{"synthetic-password-marker","synthetic-user-marker","synthetic-response-secret-marker","synthetic-location-secret-marker","0011223344556677"})
                    check(!trace.toString().contains(secret),"diagnostics do not include credentials, cookies, response bodies or Location");
                String label=language+" stage="+stage+" HTTP="+code;
                if (!expected(language,stage,code).equals(message)) failures.add(label+": "+message);
                else System.out.println("PASS "+label);
                String rendered=Messages.text("startup.error",message);
                check(rendered.endsWith(message),"dialog includes detailed error");
                check(rendered.startsWith("ru".equals(language) ? "Ошибка подключения/запуска:" : "Connection/startup failed:"),"localized dialog prefix");
            }
            check(initial.equals(Locale.getDefault()) && display.equals(Locale.getDefault(Locale.Category.DISPLAY)) && format.equals(Locale.getDefault(Locale.Category.FORMAT)),"JVM/app locale unchanged");
            for (String failure : failures) System.err.println("FAIL "+failure);
            check(failures.isEmpty(),"incorrect HTTP messages: "+failures.size()+"/"+cases);
            System.out.println("HTTP ERROR TESTS: "+cases+" PASS; stage routing, no retries/redirects, isolated state, secret-free diagnostics");
        } finally { server.stop(0); }
    }
}
