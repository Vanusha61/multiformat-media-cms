package ru.lyudvikov.cms;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import java.nio.charset.StandardCharsets;

@Configuration
public class SecurityConfig {
    @Bean PasswordEncoder passwordEncoder(){return new BCryptPasswordEncoder();}
    @Bean UserDetailsService userDetailsService(UserRepository users){
        return username -> users.findByUsername(username.toLowerCase(java.util.Locale.ROOT))
            .map(u->User.withUsername(u.getUsername()).password(u.getPasswordHash()).roles("AUTHOR").build())
            .orElseThrow(()->new UsernameNotFoundException("User not found"));
    }
    @Bean SecurityFilterChain security(HttpSecurity http) throws Exception {
        return http.csrf(csrf->csrf.disable())
            .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a->a
                .requestMatchers("/error", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html", "/actuator/health").permitAll()
                .requestMatchers(HttpMethod.POST,"/api/auth/register").permitAll()
                .requestMatchers(HttpMethod.GET,"/api/contents/**","/api/analytics/**").permitAll()
                .requestMatchers(HttpMethod.POST,"/api/contents/*/view").permitAll()
                .anyRequest().authenticated())
            .httpBasic(Customizer.withDefaults())
            .exceptionHandling(e->e.authenticationEntryPoint((req,res,ex)->{
                res.setStatus(401); res.setHeader("WWW-Authenticate","Basic realm=\"CMS\"");
                res.setContentType("application/json");res.setCharacterEncoding(StandardCharsets.UTF_8.name());
                res.getWriter().write("{\"status\":401,\"detail\":\"Authentication required\"}");
            }))
            .build();
    }
}
