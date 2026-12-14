package ru.lyudvikov.cms;

import jakarta.validation.Valid;
import java.security.Principal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.net.URI;

@RestController
@RequestMapping("/api/contents")
public class ContentController {
    private final ContentService service;
    private final RedisAnalytics analytics;
    public ContentController(ContentService service,RedisAnalytics analytics){this.service=service;this.analytics=analytics;}
    @GetMapping
    public ApiModels.ContentPage list(@RequestParam(required=false) Content.Type type,
                                    @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size){
        return service.list(type,page,size);
    }
    @GetMapping("/{id}") public ApiModels.ContentResponse get(@PathVariable long id){return service.get(id);}
    @PostMapping public ResponseEntity<ApiModels.ContentResponse> create(@Valid @RequestBody ApiModels.ContentRequest request,Principal principal){
        var content=service.create(request,principal.getName());
        return ResponseEntity.created(URI.create("/api/contents/"+content.id())).body(content);
    }
    @PutMapping("/{id}") public ApiModels.ContentResponse update(@PathVariable long id,@Valid @RequestBody ApiModels.ContentRequest request,Principal principal){
        return service.update(id,request,principal.getName());
    }
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id,Principal principal){service.delete(id,principal.getName());}
    @PostMapping("/{id}/view") public ApiModels.ViewsResponse view(@PathVariable long id, jakarta.servlet.http.HttpServletRequest request){
        // Do not trust client-supplied forwarding headers. Redis stores only a SHA-256 digest.
        String agent=request.getHeader("User-Agent");
        return service.recordView(id, request.getRemoteAddr()+"|"+(agent==null?"":agent.substring(0,Math.min(agent.length(),256))));
    }
}
