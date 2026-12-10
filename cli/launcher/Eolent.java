// The Eolent launcher for the Kotlin stack: runs the Eolent command line with the JDK alone, without a global install.
//
//     java Eolent.java <command> [options]
//
// It downloads one pinned version of com.eolentislabs.eolent:eolent-cli from Maven Central (or the Maven repository that
// EOLENT_REPOSITORY names: a staging repository, a company mirror), checks the SHA-256 pinned below, keeps the jar in
// ~/.eolent/cli/<version>/ and runs it in this JVM. The pin lives in this file only: nothing fetches a hash, so whoever
// could change the jar on a repository cannot also change the value it is checked against. The plugin's copy and an
// application's copy (written by `eolent new`) each carry the version and hash they start.
//
// This file is compiled by the JDK before any of it runs, so it is held to JDK 11 syntax and APIs (CI compiles it with
// --release 11): on JDK 11 to 24 it looks for a JDK 25 that is installed but not the default, and says how to install
// one when there is none. JDK 8 to 10 cannot run a source file at all.
//
// Where it looks, in order: EOLENT_JAVA_HOME (when set it must be a JDK 25 or later: nothing else is tried); this JVM;
// JAVA_HOME; then, all together, the JDKs that macOS's java_home and /Library/Java/JavaVirtualMachines know, Homebrew's
// openjdk@25 (keg-only, never linked into /Library/Java), SDKMAN, asdf, IntelliJ (~/.jdks), Gradle's own downloads,
// /usr/lib/jvm, and the usual folders under Program Files on Windows. A JDK is judged by the JAVA_VERSION of its release
// file, without starting it; of several, the lowest feature version of 25 or later wins, the newest update of it.
// `java Eolent.java java-home` prints the folder it would use (exit 0) and does nothing else.
//
// Nothing is written to stdout before the command line runs: stdout is the MCP channel of `eolent mcp`. The command line
// reads the pin it was started with from the system properties eolent.launcher.version and eolent.launcher.sha256.
// On another JDK the command line runs as a child process that shares this one's stdin, stdout and stderr; the child
// gets the launcher's process id (eolent.launcher.parent) and ends when the launcher ends, even after a hard kill.
// Exit codes of its own: 3 no JDK 25 found, 4 the download failed, 5 the hash does not match, 6 no pinned version.

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.stream.Stream;

public final class Eolent {
    // The pin. A copy that still has the placeholders below starts nothing.
    private static final String VERSION = "{{Version}}";
    private static final String SHA256 = "{{Sha256}}";

    private static final int MINIMUM_JDK = 25;
    private static final String CENTRAL = "https://repo1.maven.org/maven2/";
    private static final String PATH = "com/eolentislabs/eolent/eolent-cli/";

    private Eolent() {
    }

    public static void main(String[] args) throws Exception {
        // The JDK comes before the pin check on purpose: a machine with no JDK 25 learns that first (exit 3), also from the
        // unpinned repository copy (which would say exit 6 once there is a JDK), as before this launcher looked for one.
        Path home = javaHome();
        if (args.length == 1 && "java-home".equals(args[0])) {
            System.out.println(home);
            return;
        }
        if (VERSION.startsWith("{{") || !SHA256.matches("[0-9a-f]{64}")) {
            stop(6, "This launcher has no pinned version and hash. Use the copy from the Eolent plugin or from an application.");
        }
        Path jar = null;
        try {
            jar = cachedJar();
        } catch (IOException | RuntimeException e) {
            // An unreadable cache, an unwritable home folder: a message and exit 4, never a stack trace.
            stop(4, "Could not prepare eolent-cli " + VERSION + " in the cache: " + e + ".");
        }
        if (home.equals(currentHome())) {
            System.setProperty("eolent.launcher.version", VERSION);
            System.setProperty("eolent.launcher.sha256", SHA256);
            run(jar, args);
        } else {
            System.exit(runChild(home, jar, args));
        }
    }

    // ---- Finding a JDK 25 ----

    /** The JDK the command line runs on; stops with exit 3 and what to install when there is none. */
    static Path javaHome() {
        String chosen = environment("EOLENT_JAVA_HOME");
        if (chosen != null) {
            Path home = bundleHome(Path.of(chosen));
            Runtime.Version version = jdkVersion(home);
            if (version == null || version.feature() < MINIMUM_JDK) {
                stop(3, "EOLENT_JAVA_HOME is " + chosen + ", which is " + (version == null ? "not a JDK" : "JDK " + version)
                    + "; Eolent needs JDK " + MINIMUM_JDK + " or later there. Correct it or unset it.");
            }
            return normalized(home);
        }
        if (Runtime.version().feature() >= MINIMUM_JDK) {
            return currentHome();
        }
        String javaHome = environment("JAVA_HOME");
        if (javaHome != null) {
            Path home = bundleHome(Path.of(javaHome));
            Runtime.Version version = jdkVersion(home);
            if (version != null && version.feature() >= MINIMUM_JDK) {
                return normalized(home);
            }
        }
        Path best = null;
        Runtime.Version bestVersion = null;
        for (Path candidate : candidates()) {
            Runtime.Version version = jdkVersion(candidate);
            if (version != null && version.feature() >= MINIMUM_JDK && better(version, bestVersion)) {
                best = candidate;
                bestVersion = version;
            }
        }
        if (best == null) {
            stop(3, "Eolent needs a JDK " + MINIMUM_JDK + ". None was found next to this JDK " + Runtime.version().feature()
                + ". Install one (it does not have to be your default Java): " + installAdvice() + ".");
        }
        return normalized(best);
    }

    /** The lowest feature version wins (an LTS before a later release), then the newest update of it. */
    static boolean better(Runtime.Version version, Runtime.Version than) {
        if (than == null) {
            return true;
        }
        if (version.feature() != than.feature()) {
            return version.feature() < than.feature();
        }
        return version.compareToIgnoreOptional(than) > 0;
    }

    private static List<Path> candidates() {
        List<Path> found = new ArrayList<>();
        String user = System.getProperty("user.home");
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            // java_home falls back to the default JDK when no 25 is installed (exit 0): its answer is only a candidate.
            String printed = output("/usr/libexec/java_home", "-v", MINIMUM_JDK + "+");
            if (printed != null) {
                found.add(Path.of(printed));
            }
            children(found, Path.of("/Library/Java/JavaVirtualMachines"));
            children(found, Path.of(user, "Library/Java/JavaVirtualMachines"));
            for (String prefix : new String[] {"/opt/homebrew", "/usr/local"}) {
                children(found, Path.of(prefix, "opt"), "openjdk");
                children(found, Path.of(prefix, "Cellar/openjdk@" + MINIMUM_JDK));
            }
        }
        children(found, Path.of(user, ".sdkman/candidates/java"));
        children(found, Path.of(user, ".asdf/installs/java"));
        children(found, Path.of(user, ".jdks"));
        children(found, Path.of(user, ".gradle/jdks"));
        children(found, Path.of("/usr/lib/jvm"));
        if (os.contains("windows")) {
            for (String variable : new String[] {"ProgramFiles", "ProgramW6432"}) {
                String programs = environment(variable);
                if (programs != null) {
                    for (String vendor : new String[] {"Eclipse Adoptium", "Java", "Microsoft", "Amazon Corretto", "Zulu"}) {
                        children(found, Path.of(programs, vendor));
                    }
                }
            }
        }
        return found;
    }

    /** Adds the folders in a folder (those whose name starts with the prefix), and a macOS bundle's Contents/Home. */
    private static void children(List<Path> found, Path folder, String... prefix) {
        if (!Files.isDirectory(folder)) {
            return;
        }
        try (Stream<Path> entries = Files.list(folder)) {
            entries.sorted().forEach(entry -> {
                if (prefix.length > 0 && !entry.getFileName().toString().startsWith(prefix[0])) {
                    return;
                }
                found.add(entry);
                // A macOS bundle keeps the JDK at Contents/Home; Homebrew's formula (opt/openjdk@25, and each update
                // folder under Cellar/openjdk@25) at libexec/openjdk.jdk/Contents/Home.
                found.add(entry.resolve("Contents/Home"));
                found.add(entry.resolve("libexec/openjdk.jdk/Contents/Home"));
            });
        } catch (IOException | RuntimeException e) {
            // A folder that cannot be read holds no candidate.
        }
    }

    /** A folder as given, or the JDK inside it when it is a macOS bundle or a Homebrew keg (opt/openjdk@25). */
    static Path bundleHome(Path folder) {
        for (String inside : new String[] {"Contents/Home", "libexec/openjdk.jdk/Contents/Home"}) {
            if (jdkVersion(folder) == null && jdkVersion(folder.resolve(inside)) != null) {
                return folder.resolve(inside);
            }
        }
        return folder;
    }

    /** The version in a JDK's release file, when the folder has one and a java to start; else null. */
    static Runtime.Version jdkVersion(Path home) {
        if (!Files.isRegularFile(java(home)) || !Files.isExecutable(java(home))) {
            return null;
        }
        Properties release = new Properties();
        try (InputStream in = Files.newInputStream(home.resolve("release"))) {
            release.load(in);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        String value = release.getProperty("JAVA_VERSION");
        if (value == null) {
            return null;
        }
        try {
            return Runtime.Version.parse(value.replace("\"", "").trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String installAdvice() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac") && onPath("brew")) {
            return "brew install openjdk@" + MINIMUM_JDK + " (the formula, not the cask: it leaves the default Java as it is)";
        }
        if (Files.exists(Path.of(System.getProperty("user.home"), ".sdkman/candidates/java/current"))) {
            return "sdk install java <a " + MINIMUM_JDK + " from 'sdk list java'>, and answer no to making it the default";
        }
        if (os.contains("windows") && onPath("winget")) {
            return "winget install --id EclipseAdoptium.Temurin." + MINIMUM_JDK + ".JDK --override \"/qn ADDLOCAL=FeatureMain\""
                + " (the override keeps it off the PATH and JAVA_HOME)";
        }
        return "a JDK " + MINIMUM_JDK + " from https://adoptium.net";
    }

    private static boolean onPath(String program) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String folder : path.split(File.pathSeparator)) {
            if (folder.isEmpty()) {
                continue;
            }
            for (String name : new String[] {program, program + ".exe"}) {
                if (Files.isExecutable(Path.of(folder, name))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The first line a program prints, or null when it cannot run or fails. */
    private static String output(String... command) {
        if (!Files.isExecutable(Path.of(command[0]))) {
            return null;
        }
        try {
            Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            process.getOutputStream().close();
            byte[] bytes = process.getInputStream().readAllBytes();
            if (process.waitFor() != 0) {
                return null;
            }
            String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).trim();
            return text.isEmpty() ? null : text.lines().findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static Path currentHome() {
        return normalized(Path.of(System.getProperty("java.home")));
    }

    private static Path normalized(Path home) {
        try {
            return home.toRealPath();
        } catch (IOException e) {
            return home.toAbsolutePath().normalize();
        }
    }

    private static Path java(Path home) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");
        return home.resolve("bin").resolve(windows ? "java.exe" : "java");
    }

    // ---- Running the command line ----

    /** Runs the jar on another JDK, sharing stdin, stdout and stderr; returns its exit code. */
    private static int runChild(Path home, Path jar, String[] args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(java(home).toString());
        // The system properties the launcher was started with (a proxy, user.home) reach the command line too. Its other JVM
        // flags (heap size, GC) do not: they were chosen for a launcher that downloads a file, not for the command line.
        for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith("-D") && !argument.startsWith("-Djdk.internal.") && !argument.startsWith("-Deolent.launcher.")) {
                command.add(argument);
            }
        }
        command.add("-Deolent.launcher.version=" + VERSION);
        command.add("-Deolent.launcher.sha256=" + SHA256);
        command.add("-Deolent.launcher.parent=" + ProcessHandle.current().pid());
        command.add("-jar");
        command.add(jar.toString());
        for (String argument : args) {
            command.add(argument);
        }
        Process child;
        try {
            child = new ProcessBuilder(command).inheritIO().start();
        } catch (IOException e) {
            // A permission error, a bad interpreter, a binary for another architecture: a message and exit 3, no stack trace.
            stop(3, "Could not start the JDK at " + home + " (" + e.getMessage() + "). Correct EOLENT_JAVA_HOME or JAVA_HOME, or install a JDK "
                + MINIMUM_JDK + ".");
            return 3;
        }
        // A normal stop of the launcher (Ctrl+C, SIGTERM) stops the command line; after a hard kill it notices by itself.
        Thread stopChild = new Thread(() -> {
            if (child.isAlive()) {
                child.destroy();
            }
        });
        Runtime.getRuntime().addShutdownHook(stopChild);
        while (true) {
            try {
                return child.waitFor();
            } catch (InterruptedException e) {
                // Keep waiting: the shutdown hook ends the child when the launcher itself is stopped.
            }
        }
    }

    private static Path cachedJar() throws IOException, InterruptedException {
        Path folder = Path.of(System.getProperty("user.home"), ".eolent", "cli", VERSION);
        Path jar = folder.resolve("eolent-cli-" + VERSION + ".jar");
        if (Files.isRegularFile(jar)) {
            String found = sha256(jar);
            if (SHA256.equals(found)) {
                return jar;
            }
            log("The cached " + jar + " does not match the pinned hash (" + found + "); downloading it again.");
        }
        Files.createDirectories(folder);
        Path part = Files.createTempFile(folder, "eolent-cli-", ".part");
        try {
            // Every refusal below deletes the part file itself: stop() exits the JVM, which runs no finally block.
            String failure = download(part);
            if (failure != null) {
                Files.deleteIfExists(part);
                stop(4, failure);
            }
            String found = sha256(part);
            if (!SHA256.equals(found)) {
                Files.deleteIfExists(part);
                stop(5, "The downloaded eolent-cli " + VERSION + " has SHA-256 " + found + ", not the pinned " + SHA256
                    + ". It was not run. Check EOLENT_REPOSITORY and the network; never change the pin to make it pass.");
            }
            // Two first starts may race: each writes its own part file, and the rename makes the jar appear whole. On
            // Windows the rename fails while another start holds the jar open; that start installed a verified jar.
            try {
                Files.move(part, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.FileSystemException e) {
                if (!Files.isRegularFile(jar) || !SHA256.equals(sha256(jar))) {
                    throw e;
                }
                log("Another start installed eolent-cli " + VERSION + " at the same time; using it.");
            }
            return jar;
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Writes the jar to the target; returns why it could not, or null. */
    private static String download(Path target) throws InterruptedException {
        String repository = setting("eolent.repository", "EOLENT_REPOSITORY", CENTRAL);
        URI uri;
        try {
            uri = repositoryUri(repository).resolve(PATH + VERSION + "/eolent-cli-" + VERSION + ".jar");
        } catch (IllegalArgumentException e) {
            return "The repository " + repository + " is neither a URL nor a folder: " + e.getMessage();
        }
        log("Downloading eolent-cli " + VERSION + " from " + (uri.getHost() != null ? uri.getHost() : uri) + " (once per version).");
        if ("file".equals(uri.getScheme())) {
            try {
                Files.copy(Path.of(uri), target, StandardCopyOption.REPLACE_EXISTING);
                return null;
            } catch (IOException | IllegalArgumentException | java.nio.file.FileSystemNotFoundException e) {
                // Path.of refuses a file: URI with a host (file://server/share) or a query: also a failed download.
                return "Could not copy " + uri + ": " + e + ".";
            }
        }
        HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .proxy(proxy(uri))
            .build();
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).GET().build();
        HttpResponse<Path> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofFile(target));
        } catch (IOException e) {
            return "Could not download " + uri + ": " + e + ". Behind a proxy, set https.proxyHost (JAVA_TOOL_OPTIONS) or HTTPS_PROXY.";
        }
        return response.statusCode() == 200 ? null : "Could not download " + uri + ": HTTP " + response.statusCode() + ".";
    }

    // A URL with a scheme of two letters or more (https:, file:), else a folder: C:\staging on Windows, /srv/staging.
    static URI repositoryUri(String repository) {
        URI uri = repository.matches("^[A-Za-z][A-Za-z0-9+.-]+:.*") ? URI.create(repository) : Path.of(repository).toUri();
        if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()) && !"file".equals(uri.getScheme())) {
            throw new IllegalArgumentException("only https, http and file repositories are supported");
        }
        String text = uri.toString();
        return text.endsWith("/") ? uri : URI.create(text + "/");
    }

    // HttpClient uses no proxy unless it is given one. The JDK's selector honours https.proxyHost, http.proxyHost and
    // java.net.useSystemProxies; the environment variables that other tools read are the fallback when none is set.
    static ProxySelector proxy(URI uri) {
        String scheme = uri.getScheme();
        // Per scheme, as the JDK's selector reads them: http.proxyHost says nothing about https downloads.
        boolean configured = System.getProperty(scheme + ".proxyHost") != null || Boolean.getBoolean("java.net.useSystemProxies");
        if (!configured) {
            // An https download takes HTTPS_PROXY, else HTTP_PROXY (many environments set only that one); http takes HTTP_PROXY.
            String value = "https".equals(scheme) ? environment("HTTPS_PROXY") : null;
            if (value == null) {
                value = environment("HTTP_PROXY");
            }
            if (value != null && !bypassed(uri.getHost())) {
                URI proxy = URI.create(value.contains("://") ? value : "http://" + value);
                int port = proxy.getPort() > 0 ? proxy.getPort() : 80;
                return ProxySelector.of(InetSocketAddress.createUnresolved(proxy.getHost(), port));
            }
        }
        return ProxySelector.getDefault();
    }

    /** Runs the jar in this JVM, a JDK 25 or later. */
    private static void run(Path jar, String[] args) throws Exception {
        String mainClass;
        try (JarFile file = new JarFile(jar.toFile())) {
            mainClass = file.getManifest().getMainAttributes().getValue("Main-Class");
        }
        URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        Method main = loader.loadClass(mainClass).getMethod("main", String[].class);
        try {
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(file)) {
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }

    // NO_PROXY as curl reads it: comma-separated host names or domain suffixes (".example.test" or "example.test"), "*" for all.
    static boolean bypassed(String host) {
        String list = environment("NO_PROXY");
        if (list == null || host == null) {
            return false;
        }
        String name = host.toLowerCase(java.util.Locale.ROOT);
        for (String entry : list.split(",")) {
            String suffix = entry.trim().toLowerCase(java.util.Locale.ROOT).replaceFirst(":\\d+$", "");
            if (suffix.startsWith(".")) {
                suffix = suffix.substring(1);
            }
            if ("*".equals(suffix) || !suffix.isEmpty() && (name.equals(suffix) || name.endsWith("." + suffix))) {
                return true;
            }
        }
        return false;
    }

    private static String environment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            value = System.getenv(name.toLowerCase(java.util.Locale.ROOT));
        }
        return value == null || value.isBlank() ? null : value;
    }

    private static String setting(String property, String variable, String fallback) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            value = System.getenv(variable);
        }
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void log(String message) {
        System.err.println("eolent launcher: " + message);
    }

    private static void stop(int code, String message) {
        log(message);
        System.exit(code);
    }
}
