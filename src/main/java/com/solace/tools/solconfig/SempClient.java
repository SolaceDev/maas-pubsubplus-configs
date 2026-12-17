package com.solace.tools.solconfig;

import com.solace.tools.solconfig.model.HTTPMethod;
import com.solace.tools.solconfig.model.SEMPError;
import com.solace.tools.solconfig.model.SempMeta;
import com.solace.tools.solconfig.model.SempResponse;
import com.solace.tools.solconfig.model.SempSpec;
import com.solace.tools.solconfig.model.SempVersion;
import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;
import freemarker.template.TemplateExceptionHandler;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.io.StringWriter;
import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.solace.tools.solconfig.Utils.properties;

@Slf4j
public class SempClient {
    private static final String CONFIG_BASE_PATH = "/SEMP/v2/config";
    public static final int HTTP_OK = 200;
    
    private final String paginationCount = properties.getProperty("solace.tools.solconfig.pagination.count", "10");

    @Getter
    private final String baseUrl;
    @Getter
    private final String adminUser;
    @Getter
    private final String adminPwd;
    @Getter
    private String opaquePassword;
    private final HttpClient httpClient;

    public SempClient(String adminUrl, String adminUser, String adminPwd, boolean insecure, Path cacert) {
        this.baseUrl = adminUrl + CONFIG_BASE_PATH;
        this.adminUser = adminUser;
        this.adminPwd = adminPwd;

        var b = HttpClient.newBuilder();
        if (insecure) {
            Optional.ofNullable(getInscureSSLContext()).ifPresent(b::sslContext);
        } else if (Objects.nonNull(cacert)) {
            Optional.ofNullable(getSSLContextFrom(cacert)).ifPresent(b::sslContext);
        }
        this.httpClient = b
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .authenticator(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        return new PasswordAuthentication(adminUser, adminPwd.toCharArray());
                    }
                })
                .build();
    }

    private SSLContext getInscureSSLContext() {
        var trustManager = new X509ExtendedTrustManager() {
            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[]{};
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            }
        };

        try {
            var sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            return sslContext;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            Utils.errPrintlnAndExit(e, "Unable init the SSLContext!");
        }

        return null;
    }

    private SSLContext getSSLContextFrom(Path crtFile) {
        try {
            var certificate = CertificateFactory.getInstance("X.509").generateCertificate(Files.newInputStream(crtFile));
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            keyStore.setCertificateEntry("server", certificate);
            TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init(keyStore);

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustManagerFactory.getTrustManagers(), null);
            return sslContext;
        } catch (CertificateException | IOException | NoSuchAlgorithmException | KeyStoreException |
                 KeyManagementException e) {
            Utils.errPrintlnAndExit(e, "Path %s is not a valid certification!", crtFile.toAbsolutePath());
        }
        return null;
    }

    public void setOpaquePassword(String opaquePassword) {
        if (Optional.ofNullable(opaquePassword).map(String::isEmpty).orElse(true)) {
            return;
        }
        SempSpec.setupByString(this.getBrokerSpec());

        if (SempSpec.getSempVersion().compareTo(new SempVersion("2.17")) < 0) {
            Utils.errPrintlnAndExit("The SEMPv2 version of this broker is %s, Opaque Password is only supported since version 9.6(sempVersion 2.17)",
                    SempSpec.getSempVersion());
        }
        if (!baseUrl.substring(0, 5).equalsIgnoreCase("https")) {
            Utils.errPrintlnAndExit("Opaque Password is only supported over HTTPS!");
        }
        if (opaquePassword.length() < 8 || opaquePassword.length() > 128) {
            Utils.errPrintlnAndExit("Opaque Password must be between 8 and 128 characters inclusive!");
        }
        this.opaquePassword = opaquePassword;
    }

    public String uriAddOpaquePassword(String uri) {
        if (Optional.ofNullable(opaquePassword).map(String::isEmpty).orElse(true)) {
            return uri;
        }
        var q = (uri.contains("?") ? "&" : "?") + SempSpec.OPAQUE_PASSWORD + "=" + opaquePassword;
        return uri + q;
    }
    
    private String uriAddPaginationCount(String uri) {
        var q = (uri.contains("?") ? "&" : "?") + "count=" + paginationCount;
        return uri + q;
    }

    public String getBrokerSpec() {
        return sendWithResourcePath(HTTPMethod.GET.name(), "/spec", null);
    }

    /**
     * Fetches every page of a collection by following the "nextPageUri" field of each response.
     * <p>
     * A page after the first that is a SEMP error ({@code meta.error}, a response code of 400 or more,
     * or no {@code meta} at all) fails through {@link Utils#errPrintlnAndExit} instead of returning a
     * partial collection. An error on the first page is treated as an empty collection, as before.
     *
     * @param absUri MUST be a collection path
     * @return a SempResponse with the data and links of every page
     */
    public SempResponse getCollectionWithAbsoluteUri(String absUri) {
        List<SempResponse> responseList = new LinkedList<>();
        String initialUri = uriAddPaginationCount(absUri);
        Optional<String> nextPageUri = Optional.of(initialUri);
        while (nextPageUri.isPresent()) {
            String pageUri = uriAddOpaquePassword(nextPageUri.get());
            SempResponse resp = SempResponse.ofString(sendWithAbsoluteURI("GET", pageUri, null));
            // A first-page error keeps the existing skip; a later one would silently truncate the collection.
            if (!responseList.isEmpty() && isErrorResponse(resp)) {
                Optional<SempMeta> meta = Optional.ofNullable(resp.getMeta());
                Utils.errPrintlnAndExit((Exception) null,
                        "SEMP error on page %d of GET %s (responseCode=%s, error=%s), refusing to return a partial collection",
                        responseList.size() + 1, sanitizeUri(pageUri),
                        meta.map(SempMeta::getResponseCode).map(String::valueOf).orElse("none"),
                        meta.map(SempMeta::getError).map(SempMeta.SempError::getStatus).orElse("none"));
            }
            responseList.add(resp);
            nextPageUri = resp.getNextPageUri();
        }
        // Combine all paging results into one SempResponse
        Optional<SempResponse> result = responseList.stream().reduce(SempClient::mergeResponses);
        return result.orElse(null);
    }

    private static boolean isErrorResponse(SempResponse resp) {
        SempMeta meta = resp.getMeta();
        return meta == null || meta.getError() != null || meta.getResponseCode() >= 400;
    }

    /**
     * Merge {@code page} into {@code acc} by appending data and links and overwriting
     * meta when present. {@link SempResponse} guarantees non-null {@code data} and
     * {@code links}, so no null checks are needed here.
     *
     * @return the mutated accumulator {@code acc}
     */
    static SempResponse mergeResponses(SempResponse acc, SempResponse page) {
        acc.getData().addAll(page.getData());
        acc.getLinks().addAll(page.getLinks());
        Optional.ofNullable(page.getMeta()).ifPresent(acc::setMeta);
        return acc;
    }

    public String buildAbsoluteUri(String resourcePath) {
        return baseUrl + resourcePath;
    }

    /**
     * Send a SEMPv2 request, and return only the meta part of the response.
     */
    public SempMeta sendAndGetMeta(String method, String resourcePath, String payload) {
        String uri = uriAddOpaquePassword(resourcePath);
        return SempMeta.ofString(sendWithResourcePath(method, uri, payload));
    }

    public String sendWithResourcePath(String method, String resourcePath, String payload) {
        return sendWithAbsoluteURI(method, buildAbsoluteUri(resourcePath), payload);
    }

    private String sendWithAbsoluteURI(String method, String absUri, String payload) {
        log.info("Sending with absolute URI {} {}", method, sanitizeUri(absUri));
        var bp = Objects.isNull(payload) || payload.isEmpty() ?
                BodyPublishers.noBody() :
                BodyPublishers.ofString(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .method(method.toUpperCase(), bp)
                .uri(URI.create(absUri))
                .header("content-type", "application/json")
                .build();

        HttpResponse<String> response = null;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException | IOException e) {
            Utils.errPrintlnAndExit(e, "%s %s with playload:%n%s%n%s",
                    method.toUpperCase(), sanitizeUri(absUri), sanitizeJsonBody(payload), e.toString());
        }
        var body = Optional.ofNullable(response)
                .map(HttpResponse::body);
        if (body.isEmpty() || body.get().isEmpty()) {
            Utils.errPrintlnAndExit((Exception) null,
                    "%s %s returns empty body",
                    method, sanitizeUri(absUri));
        }
        log.info("{} {}\n{}\n{}", method.toUpperCase(), sanitizeUri(absUri),
                Objects.isNull(payload) || payload.isEmpty() ? "" : sanitizeJsonBody(payload), sanitizeJsonBody(body.get()));
        return body.orElse(null);
    }

    private String sanitizeUri(String input) {
        return Utils.sanitizeUrl(input);
    }

    private String sanitizeJsonBody(String input) {
        return Utils.sanitizeBody(input);
    }


    public static Map<String, Object> readMapFromJsonFile(Path confPath, boolean useTemplate) {
        try {
            if (useTemplate) {
                return (Map<String, Object>) Utils.objectMapper.readValue(freeMakerToString(confPath), Map.class);
            } else {
                return (Map<String, Object>) Utils.objectMapper.readValue(Files.readString(confPath), Map.class);
            }
        } catch (IOException e) {
            Utils.errPrintlnAndExit(e,
                    "File %s is not a valid configuration json file!",
                    confPath.toAbsolutePath());
        }
        return new HashMap<>();
    }

    private static String freeMakerToString(Path confPath) {
        try {
            Configuration cfg = new Configuration(Configuration.VERSION_2_3_31);
            cfg.setDirectoryForTemplateLoading(confPath.toAbsolutePath().getParent().toFile());
            cfg.setDefaultEncoding("UTF-8");
            cfg.setTemplateExceptionHandler(TemplateExceptionHandler.RETHROW_HANDLER);
            cfg.setLogTemplateExceptions(false);
            cfg.setWrapUncheckedExceptions(true);
            cfg.setFallbackOnNullLoopVariable(false);

            Template temp = cfg.getTemplate(confPath.getFileName().toString());
            var stringWriter = new StringWriter();
            temp.process(null, stringWriter);
            return stringWriter.toString();
        } catch (IOException | TemplateException e) {
            Utils.errPrintlnAndExit(e, "Unable to read file %s", confPath.toAbsolutePath());
            return "";
        }
    }

    /**
     * To check if the list of object name of resourceTypeFullName exist in the broker already
     */
    public Set<Map.Entry<String, Boolean>> checkIfObjectsExist(String resourceTypeFullName, List<String> objectNames) {
        var absUriList = objectNames.stream()
                .filter(n -> !n.equals("*"))
                .map(objectName -> Map.entry(objectName,
                        String.format("/%s/%s", resourceTypeFullName, objectName)))
                .collect(Collectors.toList());

        Map<String, Boolean> result = new HashMap<>();
        absUriList.forEach(entry -> {
            var meta = sendAndGetMeta(HTTPMethod.GET.toSEMPMethod(), entry.getValue(), null);
            if (meta.getResponseCode() == HTTP_OK) {
                result.put(entry.getKey(), true);
            } else if (meta.getError().getCode() == SEMPError.NOT_FOUND.getValue()) {
                result.put(entry.getKey(), false);
            } else {
                String uri = meta.getRequest().getUri();
                if (uri != null && uri.contains("Password=")) {
                    meta.getRequest().setUri(uri.replaceAll("Password=[^$]*", "Password=***"));
                }
                Utils.errPrintlnAndExit((Exception) null, "%s %s%n%s%n",
                        HTTPMethod.GET,
                        entry.getValue(),
                        meta);
            }
        });
        return result.entrySet();
    }
}
