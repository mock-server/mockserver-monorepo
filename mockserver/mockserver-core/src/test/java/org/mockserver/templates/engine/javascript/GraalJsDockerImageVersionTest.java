package org.mockserver.templates.engine.javascript;

import org.junit.Test;

import java.io.File;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;

/**
 * The {@code -graaljs} Docker image downloads its GraalJS jars itself ({@code docker/graaljs/Dockerfile}), because the
 * server jar does not bundle them. They must be the version, the set of jars and the bytes this module's JavaScript
 * template tests run against, as resolved from {@code mockserver/pom.xml}; otherwise the image ships an engine no test
 * has run. The response templates page tells library users which version to add, so it must name the same one.
 */
public class GraalJsDockerImageVersionTest {

    private static final String DOCKERFILE = "docker/graaljs/Dockerfile";
    private static final String DOCS = "jekyll-www.mock-server.com/mock_server/response_templates.html";
    private static final String MARKER = "mockserver/mockserver-core/pom.xml";
    private static final String GRAALVM_PATH = "/org/graalvm/";
    private static final String POLYGLOT = "org.graalvm.polyglot:polyglot";
    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^[ \\t]*#.*(\\r?\\n|$)");
    private static final Pattern VERSION_ARG = Pattern.compile("(?m)^ARG GRAALJS_VERSION=(\\S+)\\s*$");
    private static final Pattern DOCS_VERSION = Pattern.compile("at the version MockServer is tested with: ([0-9][0-9.]*[0-9])");
    private static final Pattern DOWNLOAD = Pattern.compile(
        "wget -O /graaljs/(\\S+) \"https://repo1\\.maven\\.org/maven2/org/graalvm/([a-z0-9/_.-]+)/([a-z0-9_.-]+)/\\$GRAALJS_VERSION/\\3-\\$GRAALJS_VERSION\\.jar\"");
    private static final Pattern CHECKSUM = Pattern.compile("\"([0-9a-f]{64})  /graaljs/(\\S+)\"");
    // the last checksum line goes straight into the check, which ends the RUN, so a mismatch fails the build
    private static final Pattern CHECKSUMS_ARE_ENFORCED = Pattern.compile(
        "(?m)^ +\"[0-9a-f]{64}  /graaljs/\\S+\" \\\\\\R +\\| sha256sum -c -$");

    @Test
    public void dockerImageDownloadsTheGraalJsVersionTheTestsRun() throws Exception {
        String testedVersion = testedGraalJsVersion();
        Matcher arg = VERSION_ARG.matcher(dockerfile());
        assertThat(DOCKERFILE + " must declare exactly one 'ARG GRAALJS_VERSION=<version>'", arg.find(), is(true));
        String imageVersion = arg.group(1);
        assertThat(DOCKERFILE + " must declare exactly one 'ARG GRAALJS_VERSION=<version>'", arg.find(), is(false));
        assertThat(DOCKERFILE + " pins GraalJS " + imageVersion + " but the tests run " + testedVersion
                + " (the org.graalvm.polyglot version in mockserver/pom.xml): set ARG GRAALJS_VERSION=" + testedVersion
                + " in " + DOCKERFILE + ", its sha256 lines, and the version in " + DOCS,
            imageVersion, is(testedVersion));
    }

    @Test
    public void dockerImageDownloadsEveryGraalJsJarTheTestsRunWith() throws Exception {
        testedGraalJsVersion();
        Map<String, String> imageArtifacts = imageDownloads();
        assertThat(DOCKERFILE + " must download the GraalJS jars on the test classpath, no more and no fewer: it downloads "
                + imageArtifacts.keySet() + " but the tests run with " + graalVmJarsOnTestClasspath().keySet()
                + " (see ./mvnw dependency:tree -pl mockserver-core -Dincludes='org.graalvm.*')",
            imageArtifacts.keySet(), is(graalVmJarsOnTestClasspath().keySet()));
    }

    @Test
    public void dockerImageChecksTheSha256OfEveryGraalJsJarTheTestsRunWith() throws Exception {
        testedGraalJsVersion();
        Map<String, String> expected = new TreeMap<>();
        for (Map.Entry<String, File> jar : graalVmJarFilesOnTestClasspath().entrySet()) {
            expected.put(jar.getKey().substring(jar.getKey().indexOf(':') + 1) + ".jar", sha256(jar.getValue()));
        }
        Map<String, String> checked = new TreeMap<>();
        Matcher checksum = CHECKSUM.matcher(dockerfile());
        while (checksum.find()) {
            assertThat(DOCKERFILE + " checks /graaljs/" + checksum.group(2) + " twice", checked.containsKey(checksum.group(2)), is(false));
            checked.put(checksum.group(2), checksum.group(1));
        }
        StringBuilder lines = new StringBuilder();
        expected.forEach((name, sha) -> lines.append("\n      \"").append(sha).append("  /graaljs/").append(name).append("\" \\"));
        assertThat(DOCKERFILE + " must sha256-check each GraalJS jar against the jar the tests run with; use these lines:" + lines,
            checked, is(expected));
        assertThat(DOCKERFILE + " must pipe those lines into '| sha256sum -c -' as the end of the RUN, or a mismatch does not fail the build",
            CHECKSUMS_ARE_ENFORCED.matcher(dockerfile()).find(), is(true));
    }

    @Test
    public void responseTemplatesPageNamesTheGraalJsVersionTheTestsRun() throws Exception {
        String testedVersion = testedGraalJsVersion();
        Matcher stated = DOCS_VERSION.matcher(read(DOCS));
        assertThat(DOCS + " must say 'at the version MockServer is tested with: <version>' in its JavaScript engine section", stated.find(), is(true));
        assertThat(DOCS + " tells library users to add GraalJS " + stated.group(1) + " but the tests run " + testedVersion
            + ": change it to " + testedVersion, stated.group(1), is(testedVersion));
    }

    /**
     * groupId:artifactId of every jar the Dockerfile downloads, to the file it saves it as. Each must be saved as
     * {@code /graaljs/<artifactId>.jar}, so no two downloads can share a file and one silently replace the other.
     */
    private static Map<String, String> imageDownloads() throws Exception {
        Map<String, String> downloads = new TreeMap<>();
        Matcher download = DOWNLOAD.matcher(dockerfile());
        while (download.find()) {
            String key = "org.graalvm." + download.group(2).replace('/', '.') + ":" + download.group(3);
            String file = download.group(1);
            assertThat(DOCKERFILE + " must save " + key + " as /graaljs/" + download.group(3) + ".jar, not /graaljs/" + file,
                file, is(download.group(3) + ".jar"));
            assertThat(DOCKERFILE + " downloads " + key + " twice", downloads.containsKey(key), is(false));
            downloads.put(key, file);
        }
        return downloads;
    }

    private static String testedGraalJsVersion() throws Exception {
        Map<String, String> jars = graalVmJarsOnTestClasspath();
        assertThat("no " + POLYGLOT + " jar on the test classpath, so there is no tested GraalJS version to compare with", jars, hasKey(POLYGLOT));
        String version = jars.get(POLYGLOT);
        assertThat("the GraalVM jars on the test classpath are not all one version: " + jars,
            new TreeSet<>(jars.values()), is(Collections.singleton(version)));
        return version;
    }

    private static Map<String, String> graalVmJarsOnTestClasspath() throws Exception {
        Map<String, String> versions = new TreeMap<>();
        graalVmJarFilesOnTestClasspath().forEach((key, file) -> versions.put(key, file.getParentFile().getName()));
        return versions;
    }

    /**
     * groupId:artifactId to file of every org.graalvm jar the tests load, read from its Maven repository path
     * ({@code .../org/graalvm/<group>/<artifact>/<version>/<artifact>-<version>.jar}).
     */
    private static Map<String, File> graalVmJarFilesOnTestClasspath() throws Exception {
        Map<String, File> jars = new TreeMap<>();
        Enumeration<URL> manifests = GraalJsDockerImageVersionTest.class.getClassLoader().getResources("META-INF/MANIFEST.MF");
        while (manifests.hasMoreElements()) {
            String path = URLDecoder.decode(manifests.nextElement().getPath(), StandardCharsets.UTF_8.name());
            int jarEnd = path.indexOf(".jar!/");
            int graalvm = path.lastIndexOf(GRAALVM_PATH, jarEnd);
            if (jarEnd < 0 || graalvm < 0 || !path.startsWith("file:")) {
                continue;
            }
            String jarPath = path.substring("file:".length(), jarEnd + ".jar".length());
            String[] segments = jarPath.substring(jarPath.lastIndexOf(GRAALVM_PATH) + GRAALVM_PATH.length()).split("/");
            if (segments.length < 4) {
                continue;
            }
            String group = String.join(".", Arrays.copyOfRange(segments, 0, segments.length - 3));
            jars.put("org.graalvm." + group + ":" + segments[segments.length - 3], new File(jarPath));
        }
        return jars;
    }

    private static String sha256(File file) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()))) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    /**
     * The Dockerfile without its comment lines, which Docker drops even inside a '\' continuation, so a commented-out
     * download or checksum does not count.
     */
    private static String dockerfile() throws Exception {
        return COMMENT_LINE.matcher(read(DOCKERFILE)).replaceAll("");
    }

    private static String read(String repositoryPath) throws Exception {
        File file = new File(locateRepositoryRoot(), repositoryPath);
        assertThat(repositoryPath + " is missing - expected at " + file, file.isFile(), is(true));
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static File locateRepositoryRoot() {
        File current = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (current != null) {
            if (new File(current, MARKER).isFile()) {
                return current;
            }
            current = current.getParentFile();
        }
        throw new IllegalStateException("could not locate the repository root by walking up from user.dir=" + System.getProperty("user.dir"));
    }
}
