package br.com.wonder.agent.core.service;

import java.util.Locale;
import java.util.Optional;

/**
 * Conta Windows sob a qual um serviço WinSW é executado.
 *
 * <ul>
 *   <li>{@link #LOCAL_SYSTEM}: conta padrão de serviços (NT AUTHORITY\SYSTEM).</li>
 *   <li>Usuário específico ({@code DOMINIO\\usuario} ou {@code .\\usuario} para conta local): necessário quando o
 *       certificado A3 (PKCS#11) só está acessível no perfil/sessão do usuário do desktop.</li>
 * </ul>
 *
 * A senha nunca é persistida: ela só é gravada no XML do WinSW durante o {@code install} e removida logo em seguida
 * (o SCM guarda a credencial). Sem senha, uma conta de usuário só pode ser "mantida" em um serviço já registrado.
 */
public record ServiceAccount(String domain, String user, String password) {

    public static final ServiceAccount LOCAL_SYSTEM = new ServiceAccount(null, "LocalSystem", null);

    @Override
    public String toString() {
        // Nunca expõe a senha em logs
        return "ServiceAccount[" + qualifiedName() + "]";
    }

    /**
     * Interpreta o valor informado em {@code --service-account}.
     *
     * @return {@link Optional#empty()} quando o valor é nulo/vazio (= manter a conta atual do serviço)
     * @throws IllegalArgumentException para formatos não suportados (ex: UPN usuario@dominio)
     */
    public static Optional<ServiceAccount> parse(String account, String password) {
        if (account == null || account.isBlank()) {
            return Optional.empty();
        }
        String a = account.strip();
        if (isLocalSystemName(a)) {
            return Optional.of(LOCAL_SYSTEM);
        }
        if (a.contains("@")) {
            throw new IllegalArgumentException("Formato de conta não suportado: '" + a
                    + "'. Use DOMINIO\\usuario (ou .\\usuario para conta local).");
        }
        String domain;
        String user;
        int sep = a.indexOf('\\');
        if (sep >= 0) {
            domain = a.substring(0, sep).strip();
            user = a.substring(sep + 1).strip();
            if (domain.isEmpty()) domain = ".";
        } else {
            domain = ".";
            user = a;
        }
        if (user.isEmpty() || user.contains("\\")) {
            throw new IllegalArgumentException("Conta de serviço inválida: '" + a + "'");
        }
        String pw = (password != null && !password.isEmpty()) ? password : null;
        return Optional.of(new ServiceAccount(domain, user, pw));
    }

    public static boolean isLocalSystemName(String name) {
        if (name == null) return false;
        String n = name.strip().toLowerCase(Locale.ROOT);
        return n.equals("localsystem") || n.equals(".\\localsystem") || n.equals("system")
                || n.equals("nt authority\\system") || n.equals("nt authority\\sistema");
    }

    public boolean isLocalSystem() {
        return domain == null && "LocalSystem".equals(user);
    }

    public boolean hasPassword() {
        return password != null;
    }

    public ServiceAccount withoutPassword() {
        return new ServiceAccount(domain, user, null);
    }

    /** Nome no formato aceito por icacls / SCM: {@code DOMINIO\\usuario} ou {@code .\\usuario}. */
    public String qualifiedName() {
        return isLocalSystem() ? "LocalSystem" : domain + "\\" + user;
    }

    /**
     * Compara com o {@code StartName} reportado pelo SCM (Win32_Service), normalizando {@code .\\} para o nome
     * do computador. Contas de domínio são comparadas sem diferenciar maiúsculas.
     */
    public boolean matchesStartName(String startName, String computerName) {
        if (startName == null) return false;
        if (isLocalSystem()) {
            return isLocalSystemName(startName);
        }
        return normalize(qualifiedName(), computerName).equals(normalize(startName, computerName));
    }

    private static String normalize(String name, String computerName) {
        String n = name.strip();
        if (n.startsWith(".\\") && computerName != null && !computerName.isBlank()) {
            n = computerName + n.substring(1);
        }
        return n.toLowerCase(Locale.ROOT);
    }
}
