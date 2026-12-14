package ru.lyudvikov.cms;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class ContentService {
    private static final Logger log=LoggerFactory.getLogger(ContentService.class);
    private final ContentRepository contents;
    private final UserRepository users;
    private final RedisAnalytics analytics;
    private final DbContentReader dbReader;
    public ContentService(ContentRepository contents,UserRepository users,RedisAnalytics analytics,DbContentReader dbReader){
        this.contents=contents;this.users=users;this.analytics=analytics;this.dbReader=dbReader;
    }
    @Transactional(readOnly=true)
    @Cacheable(cacheNames="contents",key="#id")
    public ApiModels.ContentResponse get(long id){return ApiModels.ContentResponse.from(require(id));}
    @Transactional(readOnly=true)
    public ApiModels.ContentPage list(Content.Type type,int page,int size){
        if(page<0 || size<1 || size>100) bad("page must be >=0 and size between 1 and 100");
        var pageable=PageRequest.of(page,size,Sort.by(Sort.Direction.DESC,"publishedAt").and(Sort.by(Sort.Direction.DESC,"id")));
        var ids=contents.findPageIds(type,pageable);
        if(ids.isEmpty()) return new ApiModels.ContentPage(java.util.List.of(),page,size,ids.getTotalElements(),ids.getTotalPages());
        Map<Long,Content> loaded=contents.findPageContents(ids.getContent()).stream()
            .collect(Collectors.toMap(Content::getId,Function.identity()));
        // SQL IN does not preserve input order. Reapply the stable publishedAt/id page order.
        var items=ids.getContent().stream().map(loaded::get).filter(java.util.Objects::nonNull)
            .map(ApiModels.ContentResponse::from).toList();
        return new ApiModels.ContentPage(items,page,size,ids.getTotalElements(),ids.getTotalPages());
    }
    @Transactional
    public ApiModels.ContentResponse create(ApiModels.ContentRequest request,String username){
        validate(request);
        AppUser author=users.findByUsername(username.toLowerCase(Locale.ROOT)).orElseThrow(()->new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        Content content=new Content(author);content.update(request);
        return ApiModels.ContentResponse.from(contents.saveAndFlush(content));
    }
    @Transactional
    @CacheEvict(cacheNames="contents",key="#id")
    public ApiModels.ContentResponse update(long id,ApiModels.ContentRequest request,String username){
        validate(request);
        Content content=require(id);checkOwner(content,username);content.update(request);
        return ApiModels.ContentResponse.from(contents.saveAndFlush(content));
    }
    @Transactional
    @CacheEvict(cacheNames="contents",key="#id")
    public void delete(long id,String username){
        Content content=contents.findForDelete(id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Content not found"));
        checkOwner(content,username);contents.delete(content);contents.flush();
        // Redis cannot participate in the database transaction; remove analytics only after a successful SQL commit.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){
                try { analytics.evict(id); }
                catch(RuntimeException ex){ log.warn("Content {} deleted, but Redis analytics cleanup failed",id,ex); }
            }
        });
    }
    @Transactional(readOnly=true)
    public void ensureExists(long id){if(!contents.existsById(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Content not found");}
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public ApiModels.ViewsResponse recordView(long id){
        dbReader.ensureExists(id);
        analytics.recordView(id);
        return new ApiModels.ViewsResponse(id,analytics.views(id));
    }
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public ApiModels.ViewsResponse recordView(long id,String fingerprint){
        dbReader.ensureExists(id);
        analytics.recordView(id,fingerprint);
        return new ApiModels.ViewsResponse(id,analytics.views(id));
    }
    private Content require(long id){return contents.findById(id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Content not found"));}
    private static void checkOwner(Content content,String username){
        if(!content.getAuthor().getUsername().equalsIgnoreCase(username)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Only the author can change this content");
    }
    static void validate(ApiModels.ContentRequest request){
        if(request.type()==null) bad("Content type is required");
        switch(request.type()){
            case ARTICLE -> {
                if(request.text()==null || request.text().isBlank()) bad("Article text is required");
                if(request.url()!=null || request.durationSeconds()!=null || hasEpisodes(request)) bad("Article cannot contain media fields or episodes");
            }
            case VIDEO -> {
                requireMedia(request);
                if(request.text()!=null || hasEpisodes(request)) bad("Video cannot contain article text or episodes");
            }
            case PODCAST -> {
                if(request.url()==null || request.url().isBlank()) bad("Podcast audio URL is required");
                if(!hasEpisodes(request)) bad("Podcast must have at least one episode");
                if(request.text()!=null) bad("Podcast cannot contain article text");
            }
        }
    }
    private static boolean hasEpisodes(ApiModels.ContentRequest r){return r.episodes()!=null && !r.episodes().isEmpty();}
    private static void requireMedia(ApiModels.ContentRequest r){
        if(r.url()==null || r.url().isBlank() || r.durationSeconds()==null || r.durationSeconds()<=0) bad("Video URL and positive durationSeconds are required");
    }
    private static void bad(String message){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,message);}
}
