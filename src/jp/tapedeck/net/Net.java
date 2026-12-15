package jp.tapedeck.net;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * HTTPS for Android 4.1: enables TLS 1.2 (off by default before API 20) and
 * trusts the bundled Google root CAs (assets/roots.pem) in addition to the
 * outdated system store.
 */
public final class Net {
    private static final String TAG = "TapeNet";
    private static SSLSocketFactory factory;

    private Net() {}

    public static synchronized void init(Context ctx) {
        if (factory != null) return;
        // Android 10+ has TLS 1.2/1.3 and current roots built in: use the platform as it is
        if (jp.tapedeck.Compat.MODERN) return;
        try {
            final X509TrustManager system = defaultTm(null);
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            // Harmony's PEM reader on 4.1 rejects the comment lines, so split the blocks by hand.
            String pem = readAll(ctx.getAssets().open("roots.pem"));
            int i = 0, at = 0;
            while (true) {
                int b = pem.indexOf("-----BEGIN CERTIFICATE-----", at);
                if (b < 0) break;
                int e = pem.indexOf("-----END CERTIFICATE-----", b);
                if (e < 0) break;
                String body = pem.substring(b + 27, e).replaceAll("\\s", "");
                at = e + 25;
                try {
                    byte[] der = android.util.Base64.decode(body, android.util.Base64.DEFAULT);
                    ks.setCertificateEntry("bundled" + (i++), cf.generateCertificate(new java.io.ByteArrayInputStream(der)));
                } catch (Exception ce) {
                    Log.w(TAG, "skip root: " + ce);
                }
            }
            Log.i(TAG, "bundled roots: " + i);
            final X509TrustManager bundled = defaultTm(ks);
            X509TrustManager both = new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                    system.checkClientTrusted(chain, auth);
                }
                public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                    try {
                        bundled.checkServerTrusted(chain, auth);
                    } catch (CertificateException e) {
                        system.checkServerTrusted(chain, auth);
                    }
                }
                public X509Certificate[] getAcceptedIssuers() {
                    X509Certificate[] a = system.getAcceptedIssuers(), b = bundled.getAcceptedIssuers();
                    X509Certificate[] r = new X509Certificate[a.length + b.length];
                    System.arraycopy(a, 0, r, 0, a.length);
                    System.arraycopy(b, 0, r, a.length, b.length);
                    return r;
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{both}, null);
            factory = new Tls12Factory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultSSLSocketFactory(factory);
        } catch (Exception e) {
            Log.e(TAG, "TLS init failed", e);
        }
    }

    private static X509TrustManager defaultTm(KeyStore ks) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        for (TrustManager t : tmf.getTrustManagers()) if (t instanceof X509TrustManager) return (X509TrustManager) t;
        throw new IllegalStateException("no X509TrustManager");
    }

    public static HttpURLConnection open(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof HttpsURLConnection && factory != null) ((HttpsURLConnection) c).setSSLSocketFactory(factory);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        return c;
    }

    public static String postJson(String url, Map<String, String> headers, String body) throws IOException {
        HttpURLConnection c = open(url, headers);
        try {
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] b = body.getBytes("UTF-8");
            c.setFixedLengthStreamingMode(b.length);
            OutputStream os = c.getOutputStream();
            os.write(b);
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String s = readAll(in);
            if (code >= 400) throw new IOException("HTTP " + code + ": " + s.substring(0, Math.min(200, s.length())));
            return s;
        } finally {
            c.disconnect();
        }
    }

    public static String get(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection c = open(url, headers);
        try {
            int code = c.getResponseCode();
            if (code >= 400) throw new IOException("HTTP " + code);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    public static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toString("UTF-8");
    }

    /** Wraps the platform factory to turn on TLS 1.1/1.2 and every cipher suite the platform has. */
    static final class Tls12Factory extends SSLSocketFactory {
        private final SSLSocketFactory d;
        Tls12Factory(SSLSocketFactory d) { this.d = d; }
        public String[] getDefaultCipherSuites() { return d.getDefaultCipherSuites(); }
        public String[] getSupportedCipherSuites() { return d.getSupportedCipherSuites(); }
        public Socket createSocket(Socket s, String h, int p, boolean ac) throws IOException { return fix(d.createSocket(s, h, p, ac)); }
        public Socket createSocket(String h, int p) throws IOException { return fix(d.createSocket(h, p)); }
        public Socket createSocket(String h, int p, InetAddress la, int lp) throws IOException { return fix(d.createSocket(h, p, la, lp)); }
        public Socket createSocket(InetAddress h, int p) throws IOException { return fix(d.createSocket(h, p)); }
        public Socket createSocket(InetAddress a, int p, InetAddress la, int lp) throws IOException { return fix(d.createSocket(a, p, la, lp)); }

        private Socket fix(Socket s) {
            if (s instanceof SSLSocket) {
                SSLSocket ss = (SSLSocket) s;
                ArrayList<String> want = new ArrayList<String>();
                for (String p : ss.getSupportedProtocols()) if (p.startsWith("TLS")) want.add(p);
                ss.setEnabledProtocols(want.toArray(new String[0]));
                // Prefer strong suites: put GCM/ECDHE first, drop export/anon/null.
                ArrayList<String> cs = new ArrayList<String>();
                for (String c : ss.getSupportedCipherSuites()) if (c.contains("GCM") && c.contains("ECDHE")) cs.add(c);
                for (String c : ss.getSupportedCipherSuites()) {
                    if (cs.contains(c)) continue;
                    if (c.contains("_anon_") || c.contains("NULL") || c.contains("EXPORT") || c.contains("_DES_") || c.contains("RC4") || c.contains("MD5")) continue;
                    if (c.startsWith("TLS_") || c.startsWith("SSL_")) cs.add(c);
                }
                ss.setEnabledCipherSuites(cs.toArray(new String[0]));
            }
            return s;
        }
    }
}
