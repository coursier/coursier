package coursier.bootstrap.launcher.credentials;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Java copy of coursier.credentials.GitHubTokenCredentials
 *
 * Credentials for GitHub Packages Maven repositories (https://maven.pkg.github.com), that ask for
 * credentials even for public packages, but accept any GitHub token for these. The token is read
 * from GITHUB_TOKEN, or GH_TOKEN, and only sent to https://maven.pkg.github.com.
 * Credentials.credentials() puts these after all the other ones, so that credentials explicitly
 * passed for that host take precedence.
 */
public final class GitHubTokenCredentials extends Credentials {

  private static final long serialVersionUID = 1L;

  /** The only origin these credentials are sent to */
  public static final String ORIGIN = "https://maven.pkg.github.com";

  /** User name sent along the token, that GitHub ignores */
  public static final String USER = "token";

  /** Environment variables a GitHub token is read from, in order */
  private static final String[] ENV_VARS = new String[] {"GITHUB_TOKEN", "GH_TOKEN"};

  private final Password<String> token;

  public GitHubTokenCredentials(String token) {
    this.token = new Password<>(token);
  }

  @Override
  public List<DirectCredentials> get() {
    return Collections.singletonList(new DirectCredentials(ORIGIN, USER, token.getValue()));
  }

  @Override
  public String toString() {
    return "GitHubTokenCredentials(" + token + ")";
  }

  public static Optional<GitHubTokenCredentials> fromEnv() {
    for (String name : ENV_VARS) {
      String value = System.getenv(name);
      if (value != null && !value.trim().isEmpty())
        return Optional.of(new GitHubTokenCredentials(value.trim()));
    }
    return Optional.empty();
  }
}
