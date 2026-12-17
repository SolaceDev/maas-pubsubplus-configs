package com.solace.tools.solconfig;

import com.solace.tools.solconfig.model.SempMeta;
import com.solace.tools.solconfig.model.SempResponse;
import com.solace.tools.solconfig.model.SolConfigException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SempClientTest {

    @Test
    void mergeResponses_bothPopulated_concatenatesDataAndLinks() {
        SempResponse acc = responseWith(List.of(Map.of("q", "q1")), List.of(Map.of("uri", "u1")));
        SempResponse page = responseWith(List.of(Map.of("q", "q2")), List.of(Map.of("uri", "u2")));

        SempResponse result = SempClient.mergeResponses(acc, page);

        assertSame(acc, result);
        assertEquals(2, result.getData().size());
        assertEquals(2, result.getLinks().size());
        assertEquals("q1", result.getData().get(0).get("q"));
        assertEquals("q2", result.getData().get(1).get("q"));
    }

    @Test
    void mergeResponses_pageHasEmptyDataAndLinks_returnsAccUnchanged() {
        SempResponse acc = responseWith(List.of(Map.of("q", "q1")), List.of(Map.of("uri", "u1")));
        SempResponse page = new SempResponse();

        SempResponse result = SempClient.mergeResponses(acc, page);

        assertSame(acc, result);
        assertEquals(1, result.getData().size());
        assertEquals(1, result.getLinks().size());
    }

    @Test
    void mergeResponses_accHasEmptyDataAndLinks_takesFromPage() {
        SempResponse acc = new SempResponse();
        SempResponse page = responseWith(List.of(Map.of("q", "q1")), List.of(Map.of("uri", "u1")));

        SempResponse result = SempClient.mergeResponses(acc, page);

        assertSame(acc, result);
        assertEquals(1, result.getData().size());
        assertEquals(1, result.getLinks().size());
    }

    @Test
    void mergeResponses_pageHasMeta_overwritesAccMeta() {
        SempResponse acc = new SempResponse();
        SempMeta accMeta = new SempMeta();
        accMeta.setResponseCode(200);
        acc.setMeta(accMeta);

        SempResponse page = new SempResponse();
        SempMeta pageMeta = new SempMeta();
        pageMeta.setResponseCode(204);
        page.setMeta(pageMeta);

        SempClient.mergeResponses(acc, page);

        assertNotNull(acc.getMeta());
        assertEquals(204, acc.getMeta().getResponseCode());
    }

    @Test
    void mergeResponses_pageNullMeta_preservesAccMeta() {
        SempResponse acc = new SempResponse();
        SempMeta accMeta = new SempMeta();
        accMeta.setResponseCode(200);
        acc.setMeta(accMeta);

        SempResponse page = new SempResponse();

        SempClient.mergeResponses(acc, page);

        assertNotNull(acc.getMeta());
        assertEquals(200, acc.getMeta().getResponseCode());
    }

    @Test
    void mergeResponses_reproducesProductionNpeScenario_doesNotThrow() {
        // Production case: a paginated response page came back with empty/null data and links.
        // Pre-fix this triggered NPE inside addAll. After fix, SempResponse guarantees
        // non-null collections, so merge is safe.
        SempResponse acc = new SempResponse();
        SempResponse emptyPage = new SempResponse();

        SempResponse result = SempClient.mergeResponses(acc, emptyPage);

        assertTrue(result.getData().isEmpty());
        assertTrue(result.getLinks().isEmpty());
    }

    private static SempResponse responseWith(List<Map<String, Object>> data,
                                             List<Map<String, String>> links) {
        SempResponse r = new SempResponse();
        r.setData(new LinkedList<>(data));
        r.setLinks(new LinkedList<>(links));
        return r;
    }

    private static final String PATH = "/SEMP/v2/config/msgVpns/v1/queues";
    private static final String ERROR_503 = "{\"meta\":{\"responseCode\":503," +
            "\"error\":{\"code\":-1,\"status\":\"SERVICE_UNAVAILABLE\",\"description\":\"busy\"}}}";

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String pageWithNext(String item, String nextCursor) {
        return pageWithNext(item, nextCursor, "");
    }

    private String pageWithNext(String item, String nextCursor, String extraQuery) {
        String next = "http://localhost:" + server.getAddress().getPort() + PATH + "?cursor=" + nextCursor + extraQuery;
        return "{\"data\":[{\"queueName\":\"" + item + "\"}],\"links\":[{\"uri\":\"u-" + item + "\"}]," +
                "\"meta\":{\"responseCode\":200,\"paging\":{\"cursorQuery\":\"" + nextCursor + "\",\"nextPageUri\":\"" + next + "\"}}}";
    }

    private SempClient clientServing(Supplier<String[]> pages) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] bodies = pages.get();
        server.createContext(PATH, exchange -> {
            String query = Optional.ofNullable(exchange.getRequestURI().getQuery()).orElse("");
            int index = 0;
            for (int i = 1; i < bodies.length; i++) {
                if (query.contains("cursor=p" + (i + 1))) {
                    index = i;
                }
            }
            byte[] body = bodies[index].getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return new SempClient("http://127.0.0.1:" + server.getAddress().getPort(), "admin", "admin", false, null);
    }

    private String collectionUri(SempClient client) {
        return client.getBaseUrl() + "/msgVpns/v1/queues";
    }

    @Test
    void getCollection_errorOnSecondPage_failsWithPageStatusAndMaskedUri() throws IOException {
        SempClient client = clientServing(() -> new String[]{pageWithNext("q1", "p2", "&opaquePassword=s3cret"), ERROR_503});

        SolConfigException e = assertThrows(SolConfigException.class,
                () -> client.getCollectionWithAbsoluteUri(collectionUri(client)));

        assertTrue(e.getMessage().contains("page 2"), e.getMessage());
        assertTrue(e.getMessage().contains("responseCode=503"), e.getMessage());
        assertTrue(e.getMessage().contains("error=SERVICE_UNAVAILABLE"), e.getMessage());
        assertTrue(e.getMessage().contains("cursor=p2"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cret"), e.getMessage());
    }

    @Test
    void getCollection_errorOnThirdPage_fails() throws IOException {
        SempClient client = clientServing(() -> new String[]{pageWithNext("q1", "p2"), pageWithNext("q2", "p3"), ERROR_503});

        SolConfigException e = assertThrows(SolConfigException.class,
                () -> client.getCollectionWithAbsoluteUri(collectionUri(client)));

        assertTrue(e.getMessage().contains("page 3"), e.getMessage());
    }

    @Test
    void getCollection_laterPageWithErrorObjectOnly_fails() throws IOException {
        String errorOnly = "{\"meta\":{\"error\":{\"code\":-1,\"status\":\"SERVICE_UNAVAILABLE\"}}}";
        SempClient client = clientServing(() -> new String[]{pageWithNext("q1", "p2"), errorOnly});

        SolConfigException e = assertThrows(SolConfigException.class,
                () -> client.getCollectionWithAbsoluteUri(collectionUri(client)));

        assertTrue(e.getMessage().contains("error=SERVICE_UNAVAILABLE"), e.getMessage());
    }

    @Test
    void getCollection_laterPageWithErrorCodeOnly_fails() throws IOException {
        SempClient client = clientServing(() -> new String[]{pageWithNext("q1", "p2"), "{\"meta\":{\"responseCode\":500}}"});

        SolConfigException e = assertThrows(SolConfigException.class,
                () -> client.getCollectionWithAbsoluteUri(collectionUri(client)));

        assertTrue(e.getMessage().contains("responseCode=500"), e.getMessage());
    }

    @Test
    void getCollection_laterPageWithoutMeta_fails() throws IOException {
        SempClient client = clientServing(() -> new String[]{pageWithNext("q1", "p2"), "{}"});

        SolConfigException e = assertThrows(SolConfigException.class,
                () -> client.getCollectionWithAbsoluteUri(collectionUri(client)));

        assertTrue(e.getMessage().contains("page 2"), e.getMessage());
        assertTrue(e.getMessage().contains("responseCode=none, error=none"), e.getMessage());
    }

    @Test
    void getCollection_errorOnFirstPage_isSkippedAsBefore() throws IOException {
        SempClient client = clientServing(() -> new String[]{ERROR_503});

        SempResponse result = client.getCollectionWithAbsoluteUri(collectionUri(client));

        assertTrue(result.isEmpty());
    }

    @Test
    void getCollection_laterPageOkWithoutData_keepsEarlierPages() throws IOException {
        SempClient client = clientServing(() -> new String[]{pageWithNext("q1", "p2"), "{\"meta\":{\"responseCode\":200}}"});

        SempResponse result = client.getCollectionWithAbsoluteUri(collectionUri(client));

        assertEquals(List.of(Map.of("queueName", "q1")), result.getData());
    }
}
