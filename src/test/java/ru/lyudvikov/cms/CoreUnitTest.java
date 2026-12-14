package ru.lyudvikov.cms;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CoreUnitTest {
    private ContentRepository contents;
    private UserRepository users;
    private ContentService service;
    @BeforeEach void setup(){
        contents=mock(ContentRepository.class);users=mock(UserRepository.class);
        service=new ContentService(contents,users,mock(RedisAnalytics.class),new DbContentReader(contents));
    }
    private ApiModels.ContentRequest article(String text){return new ApiModels.ContentRequest(Content.Type.ARTICLE,"Article",text,null,null,null,List.of());}
    @Test void allThreeTypesEnforceSpecificFields(){
        assertDoesNotThrow(()->ContentService.validate(article("Body")));
        assertThrows(ResponseStatusException.class,()->ContentService.validate(article(" ")));
        assertThrows(ResponseStatusException.class,()->ContentService.validate(new ApiModels.ContentRequest(Content.Type.VIDEO,"Title",null,"https://example.org/a",null,null,null)));
        assertThrows(ResponseStatusException.class,()->ContentService.validate(new ApiModels.ContentRequest(Content.Type.PODCAST,"Title",null,"https://example.org/a",null,null,List.of())));
        assertDoesNotThrow(()->ContentService.validate(new ApiModels.ContentRequest(Content.Type.PODCAST,"Title",null,"https://example.org/a",null,null,List.of(new ApiModels.EpisodeRequest("First","https://example.org/1",20)))));
    }
    @Test void otherUserCannotModifyOrDeleteContent(){
        var content=new Content(new AppUser("owner","hash"));content.update(article("Body"));
        when(contents.findById(3L)).thenReturn(Optional.of(content));
        when(contents.findForDelete(3L)).thenReturn(Optional.of(content));
        var update=assertThrows(ResponseStatusException.class,()->service.update(3,article("Changed"),"other"));
        assertEquals(HttpStatus.FORBIDDEN,update.getStatusCode());
        assertThrows(ResponseStatusException.class,()->service.delete(3,"other"));
        verify(contents,never()).saveAndFlush(any());verify(contents,never()).delete(any());
    }
    @Test void missingContentIs404AndInvalidPaginationIs400(){
        when(contents.findById(9L)).thenReturn(Optional.empty());
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(ResponseStatusException.class,()->service.get(9)).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,assertThrows(ResponseStatusException.class,()->service.list(null,-1,20)).getStatusCode());
        assertThrows(ResponseStatusException.class,()->service.list(null,0,101));
    }
    @Test void registrationNormalizesUsernameAndHashesPassword(){
        when(users.saveAndFlush(any())).thenAnswer(invocation->{AppUser u=invocation.getArgument(0);ReflectionTestUtils.setField(u,"id",1L);return u;});
        var encoder=new BCryptPasswordEncoder();
        var controller=new AuthController(users,encoder);
        var response=controller.register(new ApiModels.RegisterRequest("Student","testPassword123"));
        assertEquals("student",response.username());
        var captured=org.mockito.ArgumentCaptor.forClass(AppUser.class);
        verify(users).saveAndFlush(captured.capture());
        assertNotEquals("testPassword123",captured.getValue().getPasswordHash());
        assertTrue(encoder.matches("testPassword123",captured.getValue().getPasswordHash()));
    }
    @Test void registrationRejectsDuplicateAndTooManyPasswordBytes(){
        when(users.existsByUsername("student")).thenReturn(true);
        var controller=new AuthController(users,new BCryptPasswordEncoder());
        assertEquals(HttpStatus.CONFLICT,assertThrows(ResponseStatusException.class,()->controller.register(new ApiModels.RegisterRequest("Student","testPassword123"))).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST,assertThrows(ResponseStatusException.class,()->controller.register(new ApiModels.RegisterRequest("unique","я".repeat(40)))).getStatusCode());
    }
    @Test void contentReplacementClearsFieldsAndReplacesEpisodes(){
        var content=new Content(new AppUser("owner","hash"));
        content.update(new ApiModels.ContentRequest(Content.Type.PODCAST,"Pod",null,"https://example.org/p",null,null,List.of(new ApiModels.EpisodeRequest("Episode","https://example.org/e",60))));
        assertEquals(1,content.getEpisodes().size());
        content.update(article("New body"));
        assertEquals(Content.Type.ARTICLE,content.getType());assertNull(content.getUrl());assertTrue(content.getEpisodes().isEmpty());
        assertEquals("New body",content.getText());
    }
}
