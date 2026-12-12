package ru.lyudvikov.cms;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "contents", indexes = @Index(name = "idx_content_type_published", columnList = "type,publishedAt"))
public class Content {
    public enum Type { ARTICLE, VIDEO, PODCAST }
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Version private long version;
    @Enumerated(EnumType.STRING) @Column(nullable=false, length=16) private Type type;
    @Column(nullable=false, length=250) private String title;
    @Column(length=100000) private String text;
    @Column(length=2048) private String url;
    private Integer durationSeconds;
    @Column(nullable=false) private Instant publishedAt;
    @ManyToOne(fetch=FetchType.LAZY, optional=false) @JoinColumn(name="author_id") private AppUser author;
    @ElementCollection
    @CollectionTable(name="podcast_episodes", joinColumns=@JoinColumn(name="content_id"))
    @OrderColumn(name="episode_order")
    private List<Episode> episodes = new ArrayList<>();
    protected Content() {}
    public Content(AppUser author) { this.author = author; }
    public void update(ApiModels.ContentRequest request) {
        type=request.type(); title=request.title().trim(); text=request.text(); url=request.url();
        durationSeconds=request.durationSeconds();
        publishedAt=request.publishedAt()==null ? Instant.now() : request.publishedAt();
        episodes.clear();
        if(request.episodes()!=null) request.episodes().forEach(e -> episodes.add(new Episode(e.title().trim(), e.url(), e.durationSeconds())));
    }
    public Long getId(){return id;}
    public long getVersion(){return version;}
    public Type getType(){return type;}
    public String getTitle(){return title;}
    public String getText(){return text;}
    public String getUrl(){return url;}
    public Integer getDurationSeconds(){return durationSeconds;}
    public Instant getPublishedAt(){return publishedAt;}
    public AppUser getAuthor(){return author;}
    public List<Episode> getEpisodes(){return episodes;}

    @Embeddable
    public static class Episode {
        @Column(name="episode_title",length=250) private String title;
        @Column(name="episode_url",length=2048) private String url;
        @Column(name="episode_duration_seconds") private Integer durationSeconds;
        protected Episode(){}
        public Episode(String title,String url,Integer durationSeconds){this.title=title;this.url=url;this.durationSeconds=durationSeconds;}
        public String getTitle(){return title;}
        public String getUrl(){return url;}
        public Integer getDurationSeconds(){return durationSeconds;}
    }
}
