package ru.lyudvikov.cms;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.hibernate.validator.constraints.URL;
import java.io.Serializable;
import java.time.Instant;
import java.util.List;

public final class ApiModels {
    private ApiModels(){}
    public record RegisterRequest(
        @NotBlank @Pattern(regexp="[a-zA-Z0-9_]{3,60}") String username,
        @NotBlank @Size(min=8,max=64) String password){}
    public record UserResponse(Long id,String username) implements Serializable {}
    public record EpisodeRequest(
        @NotBlank @Size(max=250) String title,
        @NotBlank @URL(protocol="https") @Size(max=2048) String url,
        @NotNull @Positive Integer durationSeconds){}
    public record ContentRequest(
        @NotNull Content.Type type,
        @NotBlank @Size(max=250) String title,
        @Size(max=100000) String text,
        @URL(protocol="https") @Size(max=2048) String url,
        @Positive Integer durationSeconds,
        @PastOrPresent Instant publishedAt,
        @Size(max=100) List<@NotNull @Valid EpisodeRequest> episodes){}
    public record EpisodeResponse(String title,String url,Integer durationSeconds) implements Serializable {}
    public record ContentResponse(Long id,long version,Content.Type type,String title,String text,String url,
                                  Integer durationSeconds,Instant publishedAt,UserResponse author,
                                  List<EpisodeResponse> episodes) implements Serializable {
        public static ContentResponse from(Content content){
            return new ContentResponse(content.getId(),content.getVersion(),content.getType(),content.getTitle(),
                content.getText(),content.getUrl(),content.getDurationSeconds(),content.getPublishedAt(),
                new UserResponse(content.getAuthor().getId(),content.getAuthor().getUsername()),
                content.getEpisodes().stream().map(e->new EpisodeResponse(e.getTitle(),e.getUrl(),e.getDurationSeconds())).toList());
        }
    }
    public record ContentPage(List<ContentResponse> items,int page,int size,long totalElements,int totalPages){}
    public record ViewsResponse(long contentId,long views){}
}
