package br.com.wonder.agent.core.config;

import io.quarkus.runtime.annotations.RegisterForReflection;
import io.smallrye.config.DotEnvConfigSourceProvider;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.eclipse.microprofile.config.spi.ConfigSourceProvider;

import java.util.Collections;

/**
 * Carrega o arquivo {@code .env} do diretório do próprio executável {@code wonderagent.exe}
 * quando o comando é executado por caminho completo fora do diretório de instalação
 * (ex: prompt elevado padrão em {@code C:\Windows\System32}).
 */
@RegisterForReflection
public class ExecutableDirDotEnvConfigSourceProvider implements ConfigSourceProvider {

    public static final String DOTENV_LOCATION_PROP = "wonder.dotenv.location";

    @Override
    public Iterable<ConfigSource> getConfigSources(ClassLoader forClassLoader) {
        String location = System.getProperty(DOTENV_LOCATION_PROP);
        if (location == null || location.isBlank()) {
            return Collections.emptyList();
        }
        return DotEnvConfigSourceProvider.dotEnvSources(location, forClassLoader);
    }
}
