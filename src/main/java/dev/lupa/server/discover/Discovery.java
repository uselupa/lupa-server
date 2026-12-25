package dev.lupa.server.discover;

import dev.lupa.protocol.Json;
import dev.lupa.protocol.Processes;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds the Java programs running on the machine the server runs on, and connects one of them on
 * request, without restarting it: the agent that travels inside the server's jar is loaded into the
 * chosen process and told where the server is. This is what lets someone start the server, open
 * the web screen and pick their application from a list, with no file to copy and nothing to set.
 *
 * <p>It works on processes of the same operating-system user, on the same machine, and needs a full
 * JDK for the server. It is on when the server listens on this machine only, and otherwise has to
 * be asked for, since it lets a signed-in person put the agent into any such process.
 */
public final class Discovery {
    private final boolean enabled;
    private final Path data;
    private final String serverUrl;
    private final String agentKey;
    private Path agentJar;

    public Discovery(boolean enabled, Path data, String serverUrl, String agentKey) {
        this.enabled = enabled;
        this.data = data;
        this.serverUrl = serverUrl;
        this.agentKey = agentKey;
    }

    public boolean enabled() {
        return enabled;
    }

    /** The programs found, each with pid, name, a suggested application name and its language. */
    public Map<String, Object> list(Set<Long> connected) {
        List<Object> found = new ArrayList<>();
        if (!enabled) {
            return Json.object("enabled", false, "available", false, "processes", found,
                    "why", "Finding programs on this machine is off because the server accepts connections from other machines. Start it with --discover on to allow it.");
        }
        Map<String, Object> listed = Processes.list(connected);
        listed.put("enabled", true);
        return listed;
    }

    /** Loads the agent into the process and points it at this server. Null if it worked, else a sentence. */
    public synchronized String connect(long pid, String app) {
        if (!enabled) {
            return "connecting programs from here is off; start the server with --discover on";
        }
        String apart = Processes.unreachable(pid, serverUrl);
        if (apart != null) {
            return apart + " with --public-url or LUPA_PUBLIC_URL when starting the server";
        }
        try {
            return Processes.attach(pid, agentJar().toString(), "server=" + serverUrl + ",app=" + app + ",key=" + agentKey + ",stderr=off");
        } catch (IOException failure) {
            return "the agent could not be written to the data folder " + data + " (" + Processes.words(failure) + ")";
        }
    }

    /** Starts the agent inside a running Python program and points it at this server. Null if it worked. */
    public synchronized String connectPython(long pid, String app) {
        if (!enabled) {
            return "connecting programs from here is off; start the server with --discover on";
        }
        String apart = Processes.unreachable(pid, serverUrl);
        if (apart != null) {
            return apart + " with --public-url or LUPA_PUBLIC_URL when starting the server";
        }
        try {
            return Processes.joinPython(pid, carried("lupa-agent-python.zip"), serverUrl, app, agentKey);
        } catch (IOException failure) {
            return "the agent could not be written to the data folder " + data + " (" + Processes.words(failure) + ")";
        }
    }

    /** The agent jar, for an application that asks the server for it (the Spring Boot starter does). */
    public Path agentJarFile() throws IOException {
        return agentJar();
    }

    /** The agent jar: the copy inside the server's own jar, written once to the data folder. */
    private Path agentJar() throws IOException {
        if (agentJar == null || !Files.isRegularFile(agentJar)) {
            agentJar = carried("lupa-agent.jar");
        }
        return agentJar;
    }

    private Path carried(String file) throws IOException {
        try (InputStream in = Discovery.class.getResourceAsStream("/dev/lupa/server/agent/" + file)) {
            if (in == null) {
                throw new IOException("this build of the server does not carry " + file);
            }
            Files.createDirectories(data);
            Path target = data.resolve(file).toAbsolutePath();
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        }
    }

    static String name(String display) {
        return Processes.name(display);
    }

    static String suggested(String name) {
        return Processes.suggested(name);
    }

    static boolean tooling(String mainClassOrJar) {
        return Processes.tooling(mainClassOrJar);
    }
}
