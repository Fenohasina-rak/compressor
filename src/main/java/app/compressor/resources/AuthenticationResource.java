package app.compressor.resources;

import app.compressor.service.AuthenticationService;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

@Path("api/authenticate")
public class AuthenticationResource {
    private final AuthenticationService authService;
    @Inject
    public AuthenticationResource(AuthenticationService authService) {
        this.authService = authService;
    }

    @POST
    public AuthenticationService.TokenResponse token(AuthenticationService.Credentials credentials) {
        return authService.authenticate(credentials);
    }
}
