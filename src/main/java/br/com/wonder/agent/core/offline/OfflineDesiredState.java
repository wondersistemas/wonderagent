package br.com.wonder.agent.core.offline;

import br.com.wonder.agent.model.bundle.BundleManifest;

import java.time.Instant;
import java.util.Map;

/**
 * Estado desejado no modo offline: o manifesto do último pacote importado e onde seus arquivos
 * ficaram no cache ({@code download.temp-dir}). Persistido em {@code {agent.home}/offline/desired-state.json}.
 */
public record OfflineDesiredState(
    BundleManifest manifest,
    Instant importedAt,
    String bundleFileName,
    String warFile,         // caminho absoluto do WAR no cache; null se o pacote não trouxe WAR
    Map<String, String> extraWarFiles   // artifactId → caminho absoluto; null em estados gravados por versões antigas
) {
    public OfflineDesiredState(BundleManifest manifest, Instant importedAt, String bundleFileName, String warFile) {
        this(manifest, importedAt, bundleFileName, warFile, null);
    }
}
