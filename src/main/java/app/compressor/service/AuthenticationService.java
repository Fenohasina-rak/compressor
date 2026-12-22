package app.compressor.service;

import io.smallrye.jwt.build.Jwt;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.ConfigProvider;

import java.time.Duration;

@ApplicationScoped
public class AuthenticationService {
    private static final  String SESSION_USERNAME = ConfigProvider.getConfig().getValue("session.username", String.class);
    private static final  String SESSION_PASSWORD = ConfigProvider.getConfig().getValue("session.password", String.class);
    private static final  Integer TOKEN_EXPIRATION_TIME = ConfigProvider.getConfig().getValue("token.expiration.hour", Integer.class);
    public record Credentials(String username, String password) {}
    public record TokenResponse(String token) {}
    public TokenResponse authenticate(Credentials credentials){
        if (!SESSION_USERNAME.equals(credentials.username()) || !SESSION_PASSWORD.equals(credentials.password())) {
            return new TokenResponse("");
        }

        String jwt = Jwt.issuer("compressor")
                .subject(credentials.username())
                .expiresIn(Duration.ofHours(TOKEN_EXPIRATION_TIME))
                .sign();

        return new TokenResponse(jwt);

    }
}
