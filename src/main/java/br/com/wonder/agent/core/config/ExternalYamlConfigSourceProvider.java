package br.com.wonder.agent.core.config;

import io.quarkus.runtime.annotations.RegisterForReflection;
import io.smallrye.config.source.yaml.YamlConfigSource;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.eclipse.microprofile.config.spi.ConfigSourceProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.Collections;
import java.util.List;

/**
 * Carrega o {@code application.yaml} externo da instalação (CWD ou diretório do exe, decidido em
 * {@code Main}) com ordinal fixa {@value #ORDINAL}.
 *
 * <p>Substitui {@code quarkus.config.locations}: com ela o YAML externo ficava com precedência
 * acima do {@code .env} (295) e das variáveis de ambiente (300), e como o {@code init} grava valores
 * literais (ex: {@code central-url}) não havia como sobrescrevê-los pelo {@code .env}.
 * Precedência resultante: sysprops (400) &gt; env (300) &gt; .env (295) &gt; YAML externo (260)
 * &gt; application.yaml embutido (255). Um {@code config_ordinal} dentro do arquivo ainda prevalece.
 */
@RegisterForReflection
public class ExternalYamlConfigSourceProvider implements ConfigSourceProvider {

    public static final String LOCATION_PROP = "wonder.config.location";
    public static final int ORDINAL = 260;

    @Override
    public Iterable<ConfigSource> getConfigSources(ClassLoader forClassLoader) {
        String location = System.getProperty(LOCATION_PROP);
        if (location == null || location.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return List.of(new YamlConfigSource(URI.create(location).toURL(), ORDINAL));
        } catch (IOException e) {
            throw new UncheckedIOException("Falha ao carregar configuração externa: " + location, e);
        }
    }
}
