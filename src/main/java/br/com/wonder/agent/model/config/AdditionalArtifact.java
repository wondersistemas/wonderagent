package br.com.wonder.agent.model.config;

import java.util.regex.Pattern;

/**
 * Aplicação adicional desejada no mesmo runtime do WAR principal (ex: {@code probuswebr2}, {@code WMobileServer}).
 * O {@code artifactId} é também o nome do arquivo em {@code deployments/} e o contexto web.
 * Ver docs/operations/additional-apps.md.
 *
 * @param warUrl     URL do WAR no Reposilite; null no modo offline (o arquivo vem do pacote)
 * @param healthPath caminho verificado após o deploy (ex: {@code /WMobileServer/status}); null = só o deployment
 */
public record AdditionalArtifact(
    String artifactId,
    String version,
    String warUrl,
    String healthPath
) {
    // Sem ponto nem separador: o valor vem da rede (ou do pacote) e vira nome de arquivo.
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern SAFE_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    // Exige um caractere que não seja "/" depois da primeira barra: "//host" trocaria o host na resolução da URL.
    private static final Pattern SAFE_HEALTH_PATH = Pattern.compile("/([A-Za-z0-9._~-][A-Za-z0-9._~/?&=%-]{0,255})?");

    public static boolean isSafeId(String id) {
        return id != null && SAFE_ID.matcher(id).matches();
    }

    /** @return motivo pelo qual a definição não pode ser usada, ou null se é válida */
    public String validationError() {
        if (!isSafeId(artifactId)) return "artifactId inválido: " + artifactId;
        if (version == null || !SAFE_VERSION.matcher(version).matches()) return "versão inválida: " + version;
        if (healthPath != null && !SAFE_HEALTH_PATH.matcher(healthPath).matches()) {
            return "healthPath inválido: " + healthPath;
        }
        return null;
    }

    /** Nome do WAR no cache local e no pacote offline. */
    public String warFileName() {
        return artifactId + "-" + version + ".war";
    }
}
