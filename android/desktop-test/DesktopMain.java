import com.displayxr.xreallive.core.*;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Runs the Android app's core (reader + fusion + server) on a desktop JVM, so it can be checked
 * against real glasses without an Android device:
 *   java -cp out DesktopMain [--sim] [--port 8791] [--web ../web] [--seconds N]
 */
public class DesktopMain {
    public static void main(String[] args) throws Exception {
        boolean sim = false;
        int port = 8791, seconds = 0;
        String web = "web";
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--sim": sim = true; break;
                case "--port": port = Integer.parseInt(args[++i]); break;
                case "--web": web = args[++i]; break;
                case "--seconds": seconds = Integer.parseInt(args[++i]); break;
                default: throw new IllegalArgumentException(args[i]);
            }
        }
        Path root = Paths.get(web).toAbsolutePath().normalize();
        PoseState state = new PoseState(sim ? "simulated" : "XREAL One");
        Runnable src = sim ? new SimHead(state) : new XrealOneReader(state, (h, p, t) -> {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(h, p), t);
            return s;
        });
        Thread st = new Thread(src, "source");
        st.setDaemon(true);
        st.start();
        PoseServer server = new PoseServer(state, rel -> {
            Path f = root.resolve(rel).normalize();
            return f.startsWith(root) && Files.isRegularFile(f) ? Files.readAllBytes(f) : null;
        }, InetAddress.getLoopbackAddress(), port, 120);
        server.open();
        Thread ht = new Thread(server, "server");
        ht.setDaemon(true);
        ht.start();
        System.out.println("http://localhost:" + port + "/  (web root " + root + ")");
        long end = seconds > 0 ? System.currentTimeMillis() + seconds * 1000L : Long.MAX_VALUE;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(1000);
            System.out.println(state.snapshot());
        }
        server.stop();
    }
}
