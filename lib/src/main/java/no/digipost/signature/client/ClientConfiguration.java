package no.digipost.signature.client;

import no.digipost.signature.client.archive.ArchiveClient;
import no.digipost.signature.client.asice.ASiCEConfiguration;
import no.digipost.signature.client.asice.DocumentBundleProcessor;
import no.digipost.signature.client.asice.DumpDocumentBundleToDisk;
import no.digipost.signature.client.core.Sender;
import no.digipost.signature.client.core.SignatureJob;
import no.digipost.signature.client.core.WithSignatureServiceRootUrl;
import no.digipost.signature.client.core.internal.MaySpecifySender;
import no.digipost.signature.client.core.internal.configuration.ApacheHttpClientBearerTokenConfigurer;
import no.digipost.signature.client.core.internal.configuration.ApacheHttpClientBuilderConfigurer;
import no.digipost.signature.client.core.internal.configuration.ApacheHttpClientOrganizationCertificateTlsConfigurer;
import no.digipost.signature.client.core.internal.configuration.ApacheHttpClientProxyConfigurer;
import no.digipost.signature.client.core.internal.configuration.ApacheHttpClientUserAgentConfigurer;
import no.digipost.signature.client.core.internal.configuration.Configurer;
import no.digipost.signature.client.core.internal.oauth.MutualTlsTokenProvider;
import no.digipost.signature.client.security.CertificateChainValidation;
import no.digipost.signature.client.security.KeyStoreConfig;
import no.digipost.signature.client.security.OrganizationNumberValidation;
import no.digipost.signature.client.security.oauth.ClientId;
import no.digipost.signature.client.security.oauth.OAuthConfiguration;
import no.digipost.signature.client.security.oauth.Scope;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Scanner;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

import static no.digipost.signature.client.core.internal.MaySpecifySender.NO_SPECIFIED_SENDER;

public final class ClientConfiguration implements ASiCEConfiguration, WithSignatureServiceRootUrl, ArchiveClient.Configuration {

    private static final Logger LOG = Logger.getLogger(ClientConfiguration.class.getName());


    private static final String JAVA_DESCRIPTION = System.getProperty("java.vendor", "unknown Java") + ", " + System.getProperty("java.version", "unknown version");


    /**
     * The {@link HttpHeaders#USER_AGENT User-Agent} header which will be included in all requests. You may include a custom part
     * using {@link Builder#includeInUserAgent(String)}.
     */
    public static final String MANDATORY_USER_AGENT = "posten-signature-api-client-java/" + ClientMetadata.VERSION + " (" + JAVA_DESCRIPTION + ")";


    private final MaySpecifySender defaultSender;
    private final URI serviceRoot;
    private final KeyStoreConfig keyStoreConfig;
    private final Configurer<HttpClientBuilder> signatureApiHttpClientConfigurer;
    private final Configurer<HttpClientBuilder> documentDownloadsHttpClientConfigurer;
    private final Iterable<DocumentBundleProcessor> documentBundleProcessors;
    private final Clock clock;


    private ClientConfiguration(
            MaySpecifySender defaultSender,
            URI serviceRoot,
            KeyStoreConfig keyStoreConfig,
            Configurer<HttpClientBuilder> signatureApiHttpClientConfigurer,
            Configurer<HttpClientBuilder> httpClientForDocumentDownloadsConfigurer,
            Iterable<DocumentBundleProcessor> documentBundleProcessors,
            Clock clock) {

        this.keyStoreConfig = keyStoreConfig;
        this.defaultSender = defaultSender;
        this.serviceRoot = serviceRoot;
        this.signatureApiHttpClientConfigurer = signatureApiHttpClientConfigurer;
        this.documentDownloadsHttpClientConfigurer = httpClientForDocumentDownloadsConfigurer;
        this.documentBundleProcessors = documentBundleProcessors;
        this.clock = clock;
    }

    @Override
    public KeyStoreConfig getKeyStoreConfig() {
        return keyStoreConfig;
    }

    @Override
    public MaySpecifySender getDefaultSender() {
        return defaultSender;
    }

    @Override
    public Iterable<DocumentBundleProcessor> getDocumentBundleProcessors() {
        return documentBundleProcessors;
    }

    @Override
    public Clock getClock() {
        return clock;
    }

    @Override
    public URI signatureServiceRootUrl() {
        return serviceRoot;
    }


    @Override
    public HttpClient httpClientForDocumentDownloads() {
        HttpClientBuilder httpClientBuilder = HttpClientBuilder.create();
        documentDownloadsHttpClientConfigurer.applyTo(httpClientBuilder);
        return httpClientBuilder.build();
    }

    public HttpClient defaultHttpClient() {
        HttpClientBuilder httpClientBuilder = HttpClientBuilder.create();
        signatureApiHttpClientConfigurer.applyTo(httpClientBuilder);
        return httpClientBuilder.build();
    }

    /**
     * Start setting up a new {@link ClientConfiguration}. Authenticates to the API with the organization
     * certificate by default. It is recommended to {@link Builder#useOAuth(Function) use OAuth}
     * when building the configuration.
     *
     * @param keystore the organization certificate
     */
    public static Builder builder(KeyStoreConfig keystore) {
        return new Builder(keystore);
    }


    public static class Builder {

        private final KeyStoreConfig keyStoreConfig;

        final ApacheHttpClientUserAgentConfigurer userAgentConfigurer = new ApacheHttpClientUserAgentConfigurer(MANDATORY_USER_AGENT);
        private final ApacheHttpClientOrganizationCertificateTlsConfigurer organizationCertificateTls;
        private final ApacheHttpClientBuilderConfigurer signatureApiHttpClientConfigurer;
        private final ApacheHttpClientBuilderConfigurer documentDownloadsHttpClientConfigurer;
        private Configurer<HttpClientBuilder> proxyForAccessTokenEndpointConfigurer = Configurer.notConfigured();
        private Configurer<HttpClientBuilder> proxyForSignatureApiConfigurer = Configurer.notConfigured();

        private ServiceEnvironment serviceEnvironment = ServiceEnvironment.PRODUCTION;
        private Function<? super ServiceEnvironment, Optional<OAuthConfiguration>> oAuthConfigResolver = env -> Optional.empty();
        private MaySpecifySender defaultSender = NO_SPECIFIED_SENDER;
        private List<DocumentBundleProcessor> documentBundleProcessors = new ArrayList<>();
        private Clock clock = Clock.systemDefaultZone();


        private Builder(KeyStoreConfig keyStoreConfig) {
            this.keyStoreConfig = keyStoreConfig;
            this.organizationCertificateTls = new ApacheHttpClientOrganizationCertificateTlsConfigurer(keyStoreConfig, serviceEnvironment);
            // TLS is configured when building, as it depends on how to authenticate with the API
            this.signatureApiHttpClientConfigurer = new ApacheHttpClientBuilderConfigurer()
                    .socketTimeout(Duration.ofSeconds(5))
                    .connectTimeout(Duration.ofSeconds(5))
                    .connectionRequestTimeout(Duration.ofSeconds(5))
                    .responseArrivalTimeout(Duration.ofSeconds(10));
            this.documentDownloadsHttpClientConfigurer = new ApacheHttpClientBuilderConfigurer()
                    .socketTimeout(Duration.ofSeconds(5))
                    .connectTimeout(Duration.ofSeconds(10))
                    .connectionRequestTimeout(Duration.ofSeconds(10))
                    .responseArrivalTimeout(Duration.ofSeconds(60));
        }

        public Builder serviceEnvironment(ServiceEnvironment other) {
            return serviceEnvironment(current -> other);
        }

        public Builder serviceEnvironment(UnaryOperator<ServiceEnvironment> updateServiceEnvironment) {
            this.serviceEnvironment = updateServiceEnvironment.apply(this.serviceEnvironment);
            this.organizationCertificateTls.trust(serviceEnvironment);
            return this;
        }


        /**
         * Set the http proxy host used by the client.
         *
         * @param hostname the hostname
         * @param port the port
         */
        public Builder httpProxyHost(String hostname, int port) {
            return proxyHost(URI.create(hostname + ":" + port));
        }

        /**
         * Set URI to proxy host to be used by the client.
         * Only the scheme (optional, defaults to http), host, and port of the URI is used,
         * any other parts are ignored.
         *
         * @param proxyHostUri the proxy host URI
         */
        public Builder proxyHost(URI proxyHostUri) {
            return proxyHostForAccessTokenEndpoint(proxyHostUri)
                    .proxyHostForSignatureApi(proxyHostUri);
        }

        /**
         * Set URI to proxy host to be used for specifically requesting OAuth access tokens.
         * Only the scheme (optional, defaults to http), host, and port of the URI is used,
         * any other parts are ignored.
         * <p>
         * Prefer using {@link #proxyHost(URI)} to configure the client to use one proxy host for
         * <em>all</em> its network communication, unless you have a specific need to configure
         * a proxy for this <em>specifically</em>.
         *
         * @param proxyHostUri the proxy host URI
         * @see #proxyHost(URI)
         */
        public Builder proxyHostForAccessTokenEndpoint(URI proxyHostUri) {
            this.proxyForAccessTokenEndpointConfigurer = new ApacheHttpClientProxyConfigurer(HttpHost.create(proxyHostUri));
            return this;
        }

        /**
         * Set URI to proxy host to be used for specifically the Signature service API.
         * Only the scheme (optional, defaults to http), host, and port of the URI is used,
         * any other parts are ignored.
         * <p>
         * Prefer using {@link #proxyHost(URI)} to configure the client to use one proxy host for
         * <em>all</em> its network communication, unless you have a specific need to configure
         * a proxy for this <em>specifically</em>.
         *
         * @param proxyHostUri the proxy host URI
         * @see #proxyHost(URI)
         */
        public Builder proxyHostForSignatureApi(URI proxyHostUri) {
            this.proxyForSignatureApiConfigurer = new ApacheHttpClientProxyConfigurer(HttpHost.create(proxyHostUri));
            return this;
        }

        /**
         * Set the default {@link Sender} to use if not specifying sender per signature job.
         * <p>
         * Use {@link no.digipost.signature.client.portal.PortalJob.Builder#withSender(Sender) PortalJob.Builder.withSender(..)}
         * or {@link no.digipost.signature.client.direct.DirectJob.Builder#withSender(Sender) DirectJob.Builder.withSender(..)}
         * if you need to specify different senders per signature job (typically when acting as a broker on
         * behalf of multiple other organizations)
         */
        public Builder defaultSender(Sender sender) {
            this.defaultSender = MaySpecifySender.specifiedAs(sender);
            return this;
        }

        /**
         * Use OAuth for authentication to use the API, which is managed in
         * Digipost's self-service portal for managing certificates and clients.
         * This is recommended for all integrations. See the
         * <a href="https://signering-docs.readthedocs.io/en/latest/client-integration/create-client-configuration.html">docs</a>
         * for how to set it up.
         * <p>
         * The client certificate is still required to acquire access tokens and sign
         * document bundles. Tokens are cached per built configuration, so build it once and reuse it.
         * <p>
         * The API is reached on {@link ServiceEnvironment.OAuthDefaults#signatureServiceRootUrl() its own domain}
         * with standard TLS, and the API's certificate is validated against the JVM's default trust store.
         *
         * @param clientId the assigned client ID for the configured OAuth client
         * @param scope the scope for the configured OAuth client
         *
         * @see #useOAuth(Function)
         */
        public Builder useOAuth(ClientId clientId, Scope scope) {
            return useOAuth(env -> new OAuthConfiguration(env.oAuth(), clientId, scope));
        }


        /**
         * Use OAuth for authentication to use the API, which is managed in
         * Digipost's self-service portal for managing certificates and clients.
         * This is recommended for all integrations. See the
         * <a href="https://signering-docs.readthedocs.io/en/latest/client-integration/create-client-configuration.html">docs</a>
         * for how to set it up.
         * <p>
         * The client certificate is still required to acquire access tokens and sign
         * document bundles. Tokens are cached per built configuration, so build it once and reuse it.
         * <p>
         * The API is reached on {@link ServiceEnvironment.OAuthDefaults#signatureServiceRootUrl() its own domain}
         * with standard TLS, and the API's certificate is validated against the JVM's default trust store.
         *
         * @param oAuthConfigResolver use the configured {@link ServiceEnvironment} to derive the
         *                            configuration to use to acquire access tokens
         */
        public Builder useOAuth(Function<? super ServiceEnvironment, OAuthConfiguration> oAuthConfigResolver) {
            this.oAuthConfigResolver = oAuthConfigResolver.andThen(Optional::of);
            this.serviceEnvironment = serviceEnvironment.withServiceUrl(serviceEnvironment.oAuth().signatureServiceRootUrl());
            return this;
        }


        /**
         * Customize the {@link HttpHeaders#USER_AGENT User-Agent} header value to include the
         * given string.
         *
         * @param userAgentCustomPart The custom part to include in the User-Agent HTTP header.
         */
        public Builder includeInUserAgent(String userAgentCustomPart) {
            userAgentConfigurer.append("(" + userAgentCustomPart + ")");
            return this;
        }


        /**
         * Configure timeouts used for integrating with the API.
         *
         * @param timeouts the timeouts to set
         */
        public Builder timeouts(Consumer<? super TimeoutsConfigurer> timeouts) {
            timeouts.accept(signatureApiHttpClientConfigurer);
            return this;
        }

        /**
         * Configure timeouts used for downloading documents.
         * The values for these timeouts should in general be configured higher than
         * for {@link #timeouts(Consumer) default timeouts}.
         *
         * @param timeouts the timeouts to set
         */
        public Builder timeoutsForDocumentDownloads(Consumer<? super TimeoutsConfigurer> timeouts) {
            timeouts.accept(documentDownloadsHttpClientConfigurer);
            return this;
        }


        /**
         * Configure the pool used by the client to manage connections
         * used for integrating with the API.
         *
         * @param connectionPool the {@link ConnectionPoolConfigurer connection pool configuration API}
         */
        public Builder connectionPool(Consumer<? super ConnectionPoolConfigurer> connectionPool) {
            connectionPool.accept(signatureApiHttpClientConfigurer);
            return this;
        }


        /**
         * Configure the pool used by the client to manage connections
         * used specifically for downloading documents.
         *
         * @param connectionPool the {@link ConnectionPoolConfigurer connection pool configuration API}
         */
        public Builder connectionPoolForDocumentDownloads(Consumer<? super ConnectionPoolConfigurer> connectionPool) {
            connectionPool.accept(documentDownloadsHttpClientConfigurer);
            return this;
        }

        /**
         * This method allows for custom configuration of the created {@link HttpClient} if anything is
         * needed that is not already supported by other methods in {@link ClientConfiguration}.
         * <p>
         * If you still need to use this method, consider requesting first-class support for your requirement
         * on the library's <a href="https://github.com/digipost/signature-api-client-java/issues">web site on GitHub</a>.
         */
        public Builder apacheHttpClient(Consumer<? super ApacheHttpClientConfigurer> apacheHttpClientConfigurer) {
            apacheHttpClientConfigurer.accept(this.signatureApiHttpClientConfigurer);
            return this;
        }

        /**
         * This method allows for custom configuration of the created {@link HttpClient} if anything is
         * needed that is not already supported by other methods in {@link ClientConfiguration}.
         * <p>
         * If you still need to use this method, consider requesting first-class support for your requirement
         * on the library's <a href="https://github.com/digipost/signature-api-client-java/issues">web site on GitHub</a>.
         */
        public Builder apacheHttpClientForDocumentDownloads(Consumer<? super ApacheHttpClientConfigurer> apacheHttpClientConfigurer) {
            apacheHttpClientConfigurer.accept(this.documentDownloadsHttpClientConfigurer);
            return this;
        }


        /**
         * Have the library dump the generated document bundle zip files to disk before they are
         * sent to the service to create signature jobs.
         * <p>
         * The files will be given names on the format
         * <pre>{@code timestamp-[reference_from_job-]asice.zip}</pre>
         * The <em>timestamp</em> part may use a clock of your choosing, make sure to override the system clock with
         * {@link #clock(Clock)} before calling this method if that is desired.
         * <p>
         * The <em>reference_from_job</em> part is only included if the job is given such a reference using
         * {@link no.digipost.signature.client.direct.DirectJob.Builder#withReference(UUID) DirectJob.Builder.withReference(..)}
         * or {@link no.digipost.signature.client.portal.PortalJob.Builder#withReference(UUID) PortalJob.Builder.withReference(..)}.
         * Any character in the reference other than {@code A-Z}, {@code a-z}, {@code 0-9}, {@code .}, {@code _} and {@code -},
         * as well as sequences of two or more dots, are replaced with {@code _} in the file name.
         *
         * @param directory the directory to dump to. This directory must already exist, or
         *                  creating new signature jobs will fail. Miserably.
         */
        public Builder enableDocumentBundleDiskDump(Path directory) {
            return addDocumentBundleProcessor(new DumpDocumentBundleToDisk(directory, clock));
        }


        /**
         * Add a {@link DocumentBundleProcessor} which will be passed the generated zipped document bundle
         * together with the {@link SignatureJob job} it was created for. The processor is not responsible for closing
         * the stream, as this is handled by the library itself.
         *
         * <p><strong>A note on performance:</strong>
         * The processor is free to do what it want with the passed stream, but bear in mind that the time
         * used by a processor adds to the processing time to create signature jobs.
         *
         * @param processor the {@link DocumentBundleProcessor} which will be passed the generated zipped document bundle
         *                  together with the {@link SignatureJob job} it was created for.
         */
        public Builder addDocumentBundleProcessor(DocumentBundleProcessor processor) {
            documentBundleProcessors.add(processor);
            return this;
        }


        /**
         * Override which organization number which is expected from the server's certificate.
         * By default, this is the organization number of Posten Bring AS, and should <em>not</em>
         * be overridden unless you have a specific need such as doing testing against your own
         * stubbed implementation of the Posten signering API.
         *
         * @param serverOrganizationNumber the organization number expected in the server's enterprise certificate
         */
        public Builder serverOrganizationNumber(String serverOrganizationNumber) {
            return serverCertificateTrustStrategy(new OrganizationNumberValidation(serverOrganizationNumber));
        }


        /**
         * Override the validation of the server's certificate. This method is mainly
         * intended for tests if you need to override (or even disable) the default
         * validation that the server identifies itself as "Posten Bring AS". Applies only when
         * authenticating with the organization certificate, as the API's certificate is validated
         * against the JVM's default trust store when {@link #useOAuth(Function) using OAuth}.
         *
         * Calling this method for a production deployment is probably <em>not</em> what you intend to do!
         *
         * @param certificateChainValidation the validation for the server's certificate
         */
        public Builder serverCertificateTrustStrategy(CertificateChainValidation certificateChainValidation) {
            LOG.warning("Overriding server certificate TrustStrategy! This should NOT be done for any integration with Posten signering.");
            this.organizationCertificateTls.certificatChainValidation(certificateChainValidation);
            return this;
        }

        /**
         * Allows for overriding which {@link Clock} is used to convert between Java and XML,
         * may be useful for e.g. automated tests. The clock is also used to determine
         * when to refresh OAuth access tokens.
         * <p>
         * Uses the {@link Clock#systemDefaultZone() system clock with default time zone}
         * if not specified.
         */
        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public ClientConfiguration build() {
            return oAuthConfigResolver.apply(serviceEnvironment)
                .map(oAuthConfiguration -> {
                    MutualTlsTokenProvider tokenProvider = MutualTlsTokenProvider.create(
                            oAuthConfiguration, keyStoreConfig, userAgentConfigurer.andThen(proxyForAccessTokenEndpointConfigurer), clock);
                    Configurer<HttpClientBuilder> apiConfig = userAgentConfigurer
                            .andThen(proxyForSignatureApiConfigurer)
                            .andThen(new ApacheHttpClientBearerTokenConfigurer(tokenProvider::getToken, tokenProvider::invalidate));

                    return new ClientConfiguration(defaultSender,
                            serviceEnvironment.signatureServiceRootUrl(),
                            keyStoreConfig,
                            apiConfig.andThen(signatureApiHttpClientConfigurer),
                            apiConfig.andThen(documentDownloadsHttpClientConfigurer),
                            documentBundleProcessors,
                            clock);
                })
                .orElseGet(() -> {
                    Configurer<HttpClientBuilder> apiConfig = userAgentConfigurer.andThen(proxyForSignatureApiConfigurer);

                    return new ClientConfiguration(defaultSender,
                            serviceEnvironment.signatureServiceRootUrl(),
                            keyStoreConfig,
                            apiConfig.andThen(signatureApiHttpClientConfigurer.connectionManager(organizationCertificateTls)),
                            apiConfig.andThen(documentDownloadsHttpClientConfigurer.connectionManager(organizationCertificateTls)),
                            documentBundleProcessors,
                            clock);
                });
        }

    }



    static final class ClientMetadata {

        static final String VERSION;

        static {
            String version = "unknown version";
            try (InputStream versionFile = ClientMetadata.class.getResourceAsStream("version"); Scanner scanner = new Scanner(versionFile, "UTF-8")) {
                version = scanner.next();
            } catch (Exception e) {
                Logger log = Logger.getLogger(ClientMetadata.class.getName());
                log.warning(
                        "Unable to resolve library version from classpath resource 'version', because " + e.getClass().getSimpleName() + ": '" + e.getMessage() + "'" +
                        (log.isLoggable(Level.FINE) ? "" : ". Enable debug-logging for logger '" + log.getName() + "' to see full stacktrace for this warning"));
                if (log.isLoggable(Level.FINE)) {
                    log.log(Level.FINE, e, e::getMessage);
                }
            } finally {
                VERSION = version;
            }
        }

        private ClientMetadata() {}
    }

}


