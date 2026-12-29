package br.com.wonder.agent.model.bundle;

import br.com.wonder.agent.model.config.AdditionalArtifact;
import br.com.wonder.agent.model.config.DesiredState;

import java.time.Instant;
import java.util.List;

/**
 * {@code manifest.json} de um pacote offline ({@code wonder-bundle-*.zip}).
 * Gerado pelo dashboard do wonder-central ou por {@code wonderagent bundle create}.
 * Qualquer componente é opcional (um pacote só com o WAR é válido). Ver docs/operations/offline.md.
 */
public record BundleManifest(
    int formatVersion,
    Instant createdAt,
    String createdBy,          // "wonder-central" ou "wonderagent bundle create"
    String clientId,           // instalação de destino; null = pacote genérico
    String installationName,
    String artifactId,         // ex: wnfe-war
    String version,            // versão do WAR; null se o pacote não traz WAR
    String wildflyVersion,     // null = pacote não traz WildFly
    String jdkVersion,         // null = pacote não traz JDK
    String jdkPlatform,        // classifier do JDK (windows-x64 / linux-x64)
    DesiredState.DeployConfig deployConfig,
    List<BundleFile> files,
    List<AdditionalArtifact> additionalArtifacts  // aplicações adicionais; null/vazia = pacote sem extras
) {
    /** Maior formato suportado. Pacotes sem extras continuam no formato 1, aceito por agentes antigos. */
    public static final int CURRENT_FORMAT = 2;
    public static final int FORMAT_WITHOUT_EXTRAS = 1;
    public static final String MANIFEST_ENTRY = "manifest.json";

    public static final String TYPE_WAR = "war";
    public static final String TYPE_WILDFLY = "wildfly";
    public static final String TYPE_JDK = "jdk";
    /** WAR de aplicação adicional, em {@code extra/<artifactId>-<versão>.war}. */
    public static final String TYPE_EXTRA_WAR = "extra-war";
    public static final String EXTRA_DIR = "extra/";

    /** Construtor de compatibilidade para pacotes sem aplicações adicionais. */
    public BundleManifest(int formatVersion, Instant createdAt, String createdBy, String clientId,
                          String installationName, String artifactId, String version, String wildflyVersion,
                          String jdkVersion, String jdkPlatform, DesiredState.DeployConfig deployConfig,
                          List<BundleFile> files) {
        this(formatVersion, createdAt, createdBy, clientId, installationName, artifactId, version, wildflyVersion,
                jdkVersion, jdkPlatform, deployConfig, files, null);
    }

    /** Formato a gravar: o 2 só é exigido quando há extras, para não obrigar a atualizar o agente à toa. */
    public static int formatFor(List<AdditionalArtifact> extras) {
        return extras == null || extras.isEmpty() ? FORMAT_WITHOUT_EXTRAS : CURRENT_FORMAT;
    }

    public static String extraEntryName(AdditionalArtifact extra) {
        return EXTRA_DIR + extra.warFileName();
    }

    /** Aplicações adicionais, nunca null. */
    public List<AdditionalArtifact> extras() {
        return additionalArtifacts != null ? additionalArtifacts : List.of();
    }

    /**
     * @param path   caminho da entrada no ZIP (ex: {@code war/wnfe-war-2.45.1.war})
     * @param type   war | wildfly | jdk | extra-war
     * @param sha256 SHA-256 (hex minúsculo) do conteúdo
     */
    public record BundleFile(String path, String type, String sha256, long size) {}

    public java.util.Optional<BundleFile> file(String type) {
        if (files == null) return java.util.Optional.empty();
        return files.stream().filter(f -> type.equals(f.type())).findFirst();
    }
}
