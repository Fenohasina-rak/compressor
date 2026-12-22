package app.compressor.resources;

import app.compressor.service.AuthenticationService;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@Path("api/authenticate")
public class AuthenticationResource {
    private final AuthenticationService authService;
    @Inject
    public AuthenticationResource(AuthenticationService authService) {
        this.authService = authService;
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public AuthenticationService.TokenResponse token(AuthenticationService.Credentials credentials) {
        return authService.authenticate(credentials);
    }
}
