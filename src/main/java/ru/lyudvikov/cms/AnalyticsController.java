package ru.lyudvikov.cms;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.List;

@RestController
@RequestMapping("/api/analytics")
public class AnalyticsController {
    private final RedisAnalytics analytics;
    private final ContentService contents;
    public AnalyticsController(RedisAnalytics analytics,ContentService contents){this.analytics=analytics;this.contents=contents;}
    @GetMapping("/top") public List<RedisAnalytics.Rank> top(@RequestParam(defaultValue="10") int limit){
        if(limit<1 || limit>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"limit must be between 1 and 100");
        return analytics.top(limit);
    }
    @GetMapping("/{id}") public ApiModels.ViewsResponse views(@PathVariable long id){
        contents.ensureExists(id);return new ApiModels.ViewsResponse(id,analytics.views(id));
    }
}
