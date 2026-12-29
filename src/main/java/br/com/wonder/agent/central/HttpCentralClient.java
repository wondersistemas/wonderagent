package br.com.wonder.agent.central;

import br.com.wonder.agent.core.identity.AgentIdentity;
import br.com.wonder.agent.model.config.AgentStatusReport;
import br.com.wonder.agent.model.config.DesiredState;
import br.com.wonder.agent.model.config.EnrollRequest;
import br.com.wonder.agent.model.config.EnrollResponse;
import br.com.wonder.agent.model.deploy.DeployResult;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

@Slf4j
@ApplicationScoped
public class HttpCentralClient implements CentralClient {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .registerModule(new ParameterNamesModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @ConfigProperty(name = "agent.central-url", defaultValue = "https://deploy.wonder.com.br")
    String centralUrl;

    @Inject
    AgentIdentity identity;

    @ConfigProperty(name = "quarkus.rest-client.central-api.connect-timeout", defaultValue = "10000")
    long connectTimeoutMs;

    @ConfigProperty(name = "quarkus.rest-client.central-api.read-timeout", defaultValue = "30000")
    long readTimeoutMs;

    private volatile HttpClient httpClient;

    private HttpClient client() {
        if (httpClient == null) {
            synchronized (this) {
                if (httpClient == null) {
                    httpClient = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                            .build();
                }
            }
        }
        return httpClient;
    }

    @Override
    public Optional<DesiredState> fetchDesiredState(String clientId) {
        URI uri = URI.create(centralUrl + "/api/v1/agents/" + clientId + "/desired-state");
        HttpRequest request = newRequestBuilder(uri)
                .GET()
                .timeout(Duration.ofMillis(readTimeoutMs))
                .build();
        try {
            HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
            checkStatus(response, uri);
            // 204: instalação existe mas ainda não tem versão definida no central
            if (response.statusCode() == 204 || response.body() == null || response.body().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(MAPPER.readValue(response.body(), DesiredState.class));
        } catch (CentralClientException e) {
            throw e;
        } catch (Exception e) {
            throw new CentralClientException("Falha ao buscar desired-state: " + uri, e);
        }
    }

    @Override
    public void reportStatus(String clientId, AgentStatusReport report) {
        URI uri = URI.create(centralUrl + "/api/v1/agents/" + clientId + "/status");
        try {
            String body = MAPPER.writeValueAsString(report);
            HttpRequest request = newRequestBuilder(uri)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .build();
            HttpResponse<Void> response = client().send(request, HttpResponse.BodyHandlers.discarding());
            checkStatus(response, uri);
        } catch (CentralClientException e) {
            throw e;
        } catch (Exception e) {
            throw new CentralClientException("Falha ao reportar status: " + uri, e);
        }
    }

    @Override
    public void reportDeployResult(String clientId, DeployResult result) {
        URI uri = URI.create(centralUrl + "/api/v1/agents/" + clientId + "/deploy-results");
        try {
            String body = MAPPER.writeValueAsString(result);
            HttpRequest request = newRequestBuilder(uri)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .build();
            HttpResponse<Void> response = client().send(request, HttpResponse.BodyHandlers.discarding());
            checkStatus(response, uri);
        } catch (CentralClientException e) {
            throw e;
        } catch (Exception e) {
            throw new CentralClientException("Falha ao reportar deploy result: " + uri, e);
        }
    }

    @Override
    public EnrollResponse enroll(String baseUrl, String enrollKey, EnrollRequest enrollRequest) {
        String base = (baseUrl != null && !baseUrl.isBlank()) ? baseUrl : centralUrl;
        URI uri = URI.create(stripTrailingSlash(base) + "/api/v1/enroll");
        try {
            String body = MAPPER.writeValueAsString(enrollRequest);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("X-Enroll-Key", enrollKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .build();
            HttpResponse<String> response = client().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new CentralClientException("Chave de cadastro recusada pelo servidor central (HTTP "
                        + response.statusCode() + ") em " + uri, null, response.statusCode());
            }
            checkStatus(response, uri);
            EnrollResponse result = MAPPER.readValue(response.body(), EnrollResponse.class);
            if (result.clientId() == null || result.clientId().isBlank()
                    || result.token() == null || result.token().isBlank()) {
                throw new CentralClientException("Resposta de cadastro sem clientId/token: " + uri, null);
            }
            return result;
        } catch (CentralClientException e) {
            throw e;
        } catch (Exception e) {
            throw new CentralClientException("Falha no cadastro automático em " + uri + ": "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e);
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private HttpRequest.Builder newRequestBuilder(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .header("Accept", "application/json");
        if (identity != null) {
            identity.token().ifPresent(t -> builder.header("Authorization", "Bearer " + t));
        }
        return builder;
    }

    private void checkStatus(HttpResponse<?> response, URI uri) {
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            String hint = switch (status) {
                case 401 -> " (token inválido ou instalação desativada no central)";
                case 403 -> " (token não pertence a este clientId)";
                case 404 -> " (clientId não cadastrado no central)";
                default -> "";
            };
            throw new CentralClientException(
                    "Servidor central retornou HTTP " + status + hint + " para " + uri, null, status);
        }
    }

    public static class CentralClientException extends RuntimeException {
        private final int httpStatus;

        public CentralClientException(String message, Throwable cause) {
            this(message, cause, 0);
        }

        public CentralClientException(String message, Throwable cause, int httpStatus) {
            super(message, cause);
            this.httpStatus = httpStatus;
        }

        /** Status HTTP retornado pelo central; 0 para falhas de rede/serialização. */
        public int httpStatus() {
            return httpStatus;
        }
    }
}
