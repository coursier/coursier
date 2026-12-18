package coursier.bootstrap.launcher.credentials;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Java copy of coursier.parse.CredentialsParser
 */
public class CredentialsParser {

  private static final Pattern CREDENTIALS_PARSER_PATTERN = Pattern
      .compile("((?:[a-zA-Z][a-zA-Z0-9+.-]*://)?[a-zA-Z0-9.-]*(?::[0-9]+)?)(\\(.*\\))?(\\[[^\\]]*\\])?[ ]+([^ :][^:]*):(.*)");

  public static final Optional<DirectCredentials> parse(String s) {
    final Matcher m = CREDENTIALS_PARSER_PATTERN.matcher(s);
    if (m.matches()) {
      DirectCredentials cred = new DirectCredentials(m.group(1), m.group(4), m.group(5))
        .withRealmOpt(Optional.ofNullable(m.group(2)).map(r -> r.replaceFirst("^\\(", "").replaceFirst("\\)$", "")).orElseGet(() -> null));
      String options = m.group(3);
      if (options != null) {
        for (String opt : options.substring(1, options.length() - 1).split(",")) {
          opt = opt.trim();
          if (opt.isEmpty())
            continue;
          String[] kv = opt.split("=", 2);
          if (kv.length != 2)
            return Optional.empty();
          String key = kv[0].trim();
          String value = kv[1].trim();
          if (!value.equals("true") && !value.equals("false"))
            return Optional.empty();
          boolean b = Boolean.parseBoolean(value);
          switch (key) {
            case "auto":
              cred = cred.withMatchHost(b);
              break;
            case "https-only":
              cred = cred.withHttpsOnly(b);
              break;
            case "pass-on-redirect":
              cred = cred.withPassOnRedirect(b);
              break;
            case "transparent":
              // launchers never put user names in cache paths
              break;
            default:
              return Optional.empty();
          }
        }
      }
      return Optional.of(cred);
    } else {
      return Optional.empty();
    }
  }

  public static final List<DirectCredentials> parseList(String input) {
    return Arrays.stream(input.split("\\r?\\n")) // Java 11: input.lines()
      .map(s -> s.replaceFirst("^\\s+", "")) // not trimming chars on the right (password)
      .filter(s -> !s.isEmpty())
      .map(CredentialsParser::parse)
      .filter(o -> o.isPresent())
      .map(o -> o.get())
      .collect(Collectors.toList());
  }

}
