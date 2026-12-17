package com.lingcanvas.ai.creation.community;

import com.lingcanvas.ai.creation.api.CreationApiErrors;
import com.lingcanvas.ai.trade.Trade;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CommunityControllerTest {
    private static final String KEY = "fixture-post-review-key-".repeat(2);
    private final CommunityPosts posts = mock(CommunityPosts.class);

    @Test
    void reviewRequiresTheReviewCredentialAndAuthorRoutesRequireIdentity() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(posts,KEY))
                .setControllerAdvice(new CreationApiErrors()).build();
        mvc.perform(get("/internal/post-reviews")).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("REVIEW_DENIED"));
        mvc.perform(get("/internal/post-reviews").header("X-Asset-Review-Key","wrong")).andExpect(status().isForbidden());
        mvc.perform(get("/api/assets/1/post")).andExpect(status().isUnauthorized());
        verifyNoInteractions(posts);
        mvc.perform(get("/internal/post-reviews").header("X-Asset-Review-Key",KEY)).andExpect(status().isOk());
        verify(posts).pending();
        var disabled = MockMvcBuilders.standaloneSetup(new CommunityController(posts,""))
                .setControllerAdvice(new CreationApiErrors()).build();
        disabled.perform(get("/internal/post-reviews").header("X-Asset-Review-Key",KEY)).andExpect(status().isForbidden());
    }

    @Test
    void numericPublicTextDoesNotCoerceToAnApprovedString() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new CommunityController(posts,KEY))
                .setControllerAdvice(new CreationApiErrors()).build();
        mvc.perform(put("/api/assets/1/post").header(Trade.USER,12).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"shareVersion":3,"revision":0,"listed":true,"allowRemix":false,"title":123,"category":"PRODUCT","tags":[]}
                                """))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        verifyNoInteractions(posts);
    }
}
