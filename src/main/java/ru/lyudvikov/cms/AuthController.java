package ru.lyudvikov.cms;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    public AuthController(UserRepository users,PasswordEncoder passwords){this.users=users;this.passwords=passwords;}
    @PostMapping("/register") @ResponseStatus(HttpStatus.CREATED)
    public ApiModels.UserResponse register(@Valid @RequestBody ApiModels.RegisterRequest request){
        String username=request.username().toLowerCase(Locale.ROOT);
        if(request.password().getBytes(StandardCharsets.UTF_8).length>72)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Password exceeds BCrypt's 72-byte limit");
        if(users.existsByUsername(username)) throw new ResponseStatusException(HttpStatus.CONFLICT,"Username already exists");
        AppUser user=users.saveAndFlush(new AppUser(username,passwords.encode(request.password())));
        return new ApiModels.UserResponse(user.getId(),user.getUsername());
    }
}
