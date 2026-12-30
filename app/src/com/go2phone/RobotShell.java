package com.go2phone;

import android.content.SharedPreferences;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.Properties;
import java.util.UUID;

/**
 * SSH to the robot with a key made on this phone, as RoboLegion does with the laptop's key. The root password is asked once
 * to install that key and is never stored. The robot's host key is remembered on first contact and must match afterwards.
 * Used for: starting our service, the live map stream, the policy's height scan and the robot's log. Never for moving.
 */
final class RobotShell {
    static final class Result {
        final int code; final String out;
        Result(int c, String o) { code = c; out = o; }
        boolean ok() { return code == 0; }
    }

    private final File keyFile, pubFile;
    private final SharedPreferences prefs;
    private final String host, id;
    private final int port;
    private Session session;

    /** id: the address this robot was set up under. In travel mode the address differs but it must still prove to be the same robot. */
    RobotShell(File dir, SharedPreferences prefs, String host, int port, String id) {
        keyFile = new File(dir, "robot_key");
        pubFile = new File(dir, "robot_key.pub");
        this.prefs = prefs; this.host = host; this.port = port; this.id = id;
    }

    private String at() { return id + ":" + port; }
    boolean installed() { return keyFile.exists() && prefs.getBoolean("keyinstalled:" + at(), false); }
    void forgetHostKey() { prefs.edit().remove("hostkey:" + at()).apply(); }

    private static final class OnePassword implements UserInfo, UIKeyboardInteractive {
        final String pw; OnePassword(String p) { pw = p; }
        public String getPassphrase() { return null; }
        public String getPassword() { return pw; }
        public boolean promptPassword(String m) { return true; }
        public boolean promptPassphrase(String m) { return false; }
        public boolean promptYesNo(String m) { return false; }
        public void showMessage(String m) { }
        public String[] promptKeyboardInteractive(String d, String n, String i, String[] prompt, boolean[] echo) {
            String[] r = new String[prompt.length]; Arrays.fill(r, pw); return r;
        }
    }

    private Session open(String password) throws Exception {
        JSch j = new JSch();
        if (password == null) j.addIdentity(keyFile.getPath());
        Session s = j.getSession("root", host, port);
        final String known = prefs.getString("hostkey:" + at(), null);
        final String[] seen = {null};
        s.setHostKeyRepository(new HostKeyRepository() {  // checked during the key exchange, before any password is offered
            public int check(String h, byte[] key) {
                seen[0] = Base64.getEncoder().encodeToString(key);
                return known == null ? NOT_INCLUDED : known.equals(seen[0]) ? OK : CHANGED;
            }
            public void add(HostKey k, UserInfo u) { }
            public void remove(String h, String t) { }
            public void remove(String h, String t, byte[] k) { }
            public String getKnownHostsRepositoryID() { return "pinned"; }
            public HostKey[] getHostKey() { return new HostKey[0]; }
            public HostKey[] getHostKey(String h, String t) { return new HostKey[0]; }
        });
        Properties p = new Properties();
        p.put("StrictHostKeyChecking", known == null ? "no" : "yes");
        p.put("PreferredAuthentications", password == null ? "publickey" : "password,keyboard-interactive");
        s.setConfig(p);
        if (password != null) { s.setPassword(password); s.setUserInfo(new OnePassword(password)); }
        s.setServerAliveInterval(3000);
        s.setServerAliveCountMax(2);
        s.setDaemonThread(true);
        try {
            s.connect(6000);
        } catch (Exception e) {
            if (known != null && seen[0] != null && !known.equals(seen[0]))
                throw new Exception("this is not the robot this phone knows (its SSH identity changed)");
            String m = String.valueOf(e.getMessage());
            if (m.contains("Auth ") || m.contains("uthentication fail"))
                throw new Exception(password != null ? "wrong password" : "the robot no longer accepts this phone: set it up again");
            throw e;
        }
        if (known == null) prefs.edit().putString("hostkey:" + at(), seen[0]).apply();
        return s;
    }

    /** Make this phone's key if needed and append it to the robot's authorized_keys, using the password once. */
    synchronized void install(String password) throws Exception {
        if (!keyFile.exists() || !pubFile.exists()) {
            KeyPair k = KeyPair.genKeyPair(new JSch(), KeyPair.ECDSA, 256);
            try (FileOutputStream f = new FileOutputStream(keyFile)) { k.writePrivateKey(f); }
            try (FileOutputStream f = new FileOutputStream(pubFile)) {
                k.writePublicKey(f, "go2-phone-" + UUID.randomUUID().toString().substring(0, 8));
            }
        }
        String pub = pub(), b64 = pub.split(" ")[1];
        Session s = open(password);
        try {
            Result r = run(s, "umask 077; mkdir -p ~/.ssh; f=~/.ssh/authorized_keys; touch $f; "
                    + "[ -n \"$(tail -c1 $f)\" ] && echo >> $f; grep -qF '" + b64 + "' $f || "
                    + "echo 'no-port-forwarding,no-agent-forwarding,no-X11-forwarding,no-pty " + pub + "' >> $f; "
                    + "grep -qF '" + b64 + "' $f", 10000);
            if (!r.ok()) throw new Exception("could not write the key on the robot: " + r.out);
        } finally { s.disconnect(); }
        open(null).disconnect();  // proves that the key works before we say so
        prefs.edit().putBoolean("keyinstalled:" + at(), true).apply();
    }

    private String pub() throws Exception { return new String(Files.readAllBytes(pubFile.toPath()), StandardCharsets.UTF_8).trim(); }

    /** Take this phone's key off the robot again. */
    void uninstall() throws Exception {
        Result r = exec("sed -i '/ " + pub().split(" ")[2] + "$/d' ~/.ssh/authorized_keys", 8000);
        if (!r.ok()) throw new Exception(r.out);
        prefs.edit().remove("keyinstalled:" + at()).apply();
        close();
    }

    private synchronized Session session() throws Exception {
        if (session == null || !session.isConnected()) session = open(null);
        return session;
    }

    Result exec(String cmd, int timeoutMs) throws Exception { return run(session(), cmd, timeoutMs); }

    /** A long-running command; the caller connects it, reads its output and disconnects it. */
    ChannelExec start(String cmd) throws Exception {
        ChannelExec c = (ChannelExec) session().openChannel("exec");
        c.setCommand(cmd);
        return c;
    }

    private static Result run(Session s, String cmd, int timeoutMs) throws Exception {
        ChannelExec c = (ChannelExec) s.openChannel("exec");
        try {
            c.setCommand("{ " + cmd + "\n} 2>&1");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            InputStream in = c.getInputStream();
            c.connect(5000);
            byte[] b = new byte[8192];
            long end = System.nanoTime() + timeoutMs * 1000000L;
            while (true) {
                while (in.available() > 0) { int n = in.read(b); if (n > 0) out.write(b, 0, n); }
                if (c.isClosed() && in.available() == 0) break;
                if (System.nanoTime() > end) throw new Exception("the robot did not answer in time");
                Thread.sleep(15);
            }
            return new Result(c.getExitStatus(), out.toString("UTF-8").trim());
        } finally { c.disconnect(); }
    }

    synchronized void close() { if (session != null) session.disconnect(); session = null; }
}
