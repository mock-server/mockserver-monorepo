package org.mockserver.matchers;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;

/**
 * XmlStringMatcher shares one XML input factory, one document builder factory and one compiled
 * comment-stripping stylesheet across every matcher and thread. Sharing them must not loosen the
 * DTD and external-entity hardening, and must not let one caller's document reach another's.
 */
public class XmlStringMatcherHardeningTest {

    private static final int THREADS = 8;
    private static final int ITERATIONS = 100;
    private static final int OVER_LIMIT = XmlStringMatcher.MAX_ELEMENT_DEPTH + 44;

    private final MockServerLogger logger = new MockServerLogger(XmlStringMatcherHardeningTest.class);
    private final String secret = "SECRET-" + UUID.randomUUID();
    private Path secretFile;
    private Path deepFile;

    @Before
    public void createEntityTargets() throws Exception {
        secretFile = Files.createTempFile("xml-matcher-xxe", ".txt");
        Files.write(secretFile, secret.getBytes(StandardCharsets.UTF_8));
        deepFile = Files.createTempFile("xml-matcher-xxe-deep", ".xml");
        Files.write(deepFile, nested(OVER_LIMIT).getBytes(StandardCharsets.UTF_8));
    }

    @After
    public void deleteEntityTargets() throws Exception {
        Files.deleteIfExists(secretFile);
        Files.deleteIfExists(deepFile);
    }

    private static String nested(int depth) {
        StringBuilder xml = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            xml.append("<n>");
        }
        xml.append("x");
        for (int i = 0; i < depth; i++) {
            xml.append("</n>");
        }
        return xml.toString();
    }

    private String externalEntityDocument(Path target) {
        return "<!DOCTYPE a [<!ENTITY e SYSTEM \"" + target.toUri() + "\">]><a>&e;</a>";
    }

    // the other side declares a doctype too, so the comparison turns only on whether the entity was expanded
    private static String withUnusedDoctype(String text) {
        return "<!DOCTYPE a [<!ENTITY unused \"u\">]><a>" + text + "</a>";
    }

    @Test
    public void shouldNotResolveAnExternalEntityInTheRequestBody() {
        XmlStringMatcher matcher = new XmlStringMatcher(logger, withUnusedDoctype(secret));

        // a resolved entity would make the body read the secret, which is exactly what the expectation holds
        assertThat(matcher.matches(externalEntityDocument(secretFile)), is(false));
    }

    @Test
    public void shouldNotResolveAnExternalEntityInTheExpectation() {
        XmlStringMatcher matcher = new XmlStringMatcher(logger, externalEntityDocument(secretFile));
        MatchDifference context = new MatchDifference(true, request()).currentField(MatchDifference.Field.BODY);

        assertThat(matcher.matches(context, withUnusedDoctype("other")), is(false));
        assertThat(String.valueOf(context.getAllDifferences()), not(containsString(secret)));
    }

    @Test
    public void shouldNotExpandAnInternalEntity() {
        String entityDocument = "<!DOCTYPE a [<!ENTITY e \"expanded\">]><a>&e;</a>";

        assertThat(new XmlStringMatcher(logger, withUnusedDoctype("expanded")).matches(entityDocument), is(false));
        assertThat(new XmlStringMatcher(logger, entityDocument).matches(withUnusedDoctype("expanded")), is(false));
        assertThat(new XmlStringMatcher(logger, "<a>expanded</a>").matches(entityDocument), is(false));
    }

    @Test
    public void shouldNotExpandEntitiesWhenCheckingTheExpectationDepth() {
        assertThat(XmlStringMatcher.exceedsMaxElementDepth(nested(OVER_LIMIT)), is(true));
        assertThat(XmlStringMatcher.exceedsMaxElementDepth("<!DOCTYPE a [<!ENTITY e \"" + nested(OVER_LIMIT).replace("<", "&#60;") + "\">]><a>&e;</a>"), is(false));
        assertThat(XmlStringMatcher.exceedsMaxElementDepth(externalEntityDocument(deepFile)), is(false));
    }

    @Test
    public void shouldKeepEachConcurrentMatchToItsOwnDocument() throws Exception {
        List<String> failures = runConcurrently(thread -> {
            for (int iteration = 0; iteration < ITERATIONS; iteration++) {
                String own = "<order thread=\"" + thread + "\"><!-- " + iteration + " --><id>" + iteration + "</id>\n  <item>S-" + thread + "</item></order>";
                String other = "<order thread=\"" + ((thread + 1) % THREADS) + "\"><id>" + iteration + "</id><item>S-" + thread + "</item></order>";
                XmlStringMatcher matcher = new XmlStringMatcher(logger, "<order thread=\"" + thread + "\"><id>" + iteration + "</id><item>S-" + thread + "</item></order>");
                if (!matcher.matches(own)) {
                    return "thread " + thread + " iteration " + iteration + " did not match its own document";
                }
                if (matcher.matches(other)) {
                    return "thread " + thread + " iteration " + iteration + " matched another thread's document";
                }
            }
            return null;
        });
        failures.removeIf(failure -> failure == null);
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    @Test
    public void shouldCheckEachConcurrentExpectationDepthOnItsOwnDocument() throws Exception {
        String deep = nested(OVER_LIMIT);
        String shallow = nested(XmlStringMatcher.MAX_ELEMENT_DEPTH);
        List<String> failures = runConcurrently(thread -> {
            for (int iteration = 0; iteration < ITERATIONS; iteration++) {
                boolean expectDeep = (thread + iteration) % 2 == 0;
                if (XmlStringMatcher.exceedsMaxElementDepth(expectDeep ? deep : shallow) != expectDeep) {
                    return "thread " + thread + " iteration " + iteration + " got the wrong depth for a " + (expectDeep ? "deep" : "shallow") + " document";
                }
            }
            return null;
        });
        failures.removeIf(failure -> failure == null);
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    private static List<String> runConcurrently(ThreadTask task) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int thread = 0; thread < THREADS; thread++) {
                int threadNumber = thread;
                futures.add(executor.submit(() -> {
                    start.await();
                    return task.run(threadNumber);
                }));
            }
            start.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get(120, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    interface ThreadTask {
        String run(int thread) throws Exception;
    }
}
