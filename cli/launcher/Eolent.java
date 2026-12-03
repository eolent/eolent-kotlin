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
// --release 11): on JDK 11 to 24 it can still say that Eolent needs JDK 25. JDK 8 to 10 cannot run a source file at all.
//
// Nothing is written to stdout before the command line runs: stdout is the MCP channel of `eolent mcp`. The command line
// reads the pin it was started with from the system properties eolent.launcher.version and eolent.launcher.sha256.
// Exit codes of its own: 3 the JDK is too old, 4 the download failed, 5 the hash does not match, 6 no pinned version.

import java.io.IOException;
import java.io.InputStream;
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
import java.util.jar.JarFile;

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
        if (Runtime.version().feature() < MINIMUM_JDK) {
            stop(3, "Eolent needs JDK " + MINIMUM_JDK + " or later; this is JDK " + Runtime.version()
                + ". Put a JDK " + MINIMUM_JDK + " first on the PATH (java -version shows which one runs).");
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
        System.setProperty("eolent.launcher.version", VERSION);
        System.setProperty("eolent.launcher.sha256", SHA256);
        run(jar, args);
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
