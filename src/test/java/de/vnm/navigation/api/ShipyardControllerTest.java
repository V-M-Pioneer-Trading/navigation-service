package de.vnm.navigation.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.vnm.navigation.auth.Session;
import de.vnm.navigation.introspection.TestCenter;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import de.vnm.navigation.exception.ApiException;
import de.vnm.navigation.exception.GlobalExceptionHandler;
import de.vnm.navigation.service.CachedResourceService;
import de.vnm.navigation.service.ShipyardService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(ShipyardController.class)
@Import(GlobalExceptionHandler.class)
class ShipyardControllerTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;

    @MockitoBean ShipyardService shipyardService;

    /** What TestCenter.OPERATOR_BEARER verifies to, so mocks can match on the exact session. */
    private static final Session OPERATOR = TestCenter.OPERATOR;

    /**
     * One fixed token for the whole class. The controller forwards the caller's inbound
     * header onward verbatim, so a stub matching on these exact bytes is itself the proof
     * that the header reaches the service unchanged.
     */
    private static final String OPERATOR_BEARER = TestCenter.OPERATOR_BEARER;

    @DynamicPropertySource
    static void center(DynamicPropertyRegistry registry) {
        TestCenter.register(registry);
    }

    private static final String SYMBOL = "X1-FQ86-B29";

    @Test
    void getShipyard_returns200WithData() throws Exception {
        when(shipyardService.get(SYMBOL, OPERATOR, false, OPERATOR_BEARER)).thenReturn(new CachedResourceService.Answer(shipyardJson(), null));

        mockMvc.perform(get("/api/navigation/v1/waypoints/{symbol}/shipyard", SYMBOL)
                        .header("Authorization", OPERATOR_BEARER))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.symbol").value(SYMBOL));
    }

    @Test
    void getShipyard_forceRefresh_passedToService() throws Exception {
        when(shipyardService.get(SYMBOL, OPERATOR, true, OPERATOR_BEARER)).thenReturn(new CachedResourceService.Answer(shipyardJson(), null));

        mockMvc.perform(get("/api/navigation/v1/waypoints/{symbol}/shipyard", SYMBOL)
                        .param("forceRefresh", "true")
                        .header("Authorization", OPERATOR_BEARER))
               .andExpect(status().isOk());

        verify(shipyardService).get(SYMBOL, OPERATOR, true, OPERATOR_BEARER);
    }

    @Test
    void getShipyard_noToken_stillReachesTheService() throws Exception {
        when(shipyardService.get(SYMBOL, null, false, null)).thenReturn(new CachedResourceService.Answer(shipyardJson(), null));

        mockMvc.perform(get("/api/navigation/v1/waypoints/{symbol}/shipyard", SYMBOL))
               .andExpect(status().isOk());
    }

    @Test
    void getShipyard_waypointHasNoShipyard_propagatesNotFound() throws Exception {
        when(shipyardService.get(any(), any(), anyBoolean(), any()))
                .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "no shipyard"));

        mockMvc.perform(get("/api/navigation/v1/waypoints/{symbol}/shipyard", SYMBOL)
                        .header("Authorization", OPERATOR_BEARER))
               .andExpect(status().isNotFound());
    }

    @Test
    void refreshShipyard_returns200WithUpdatedData() throws Exception {
        when(shipyardService.refresh(SYMBOL, OPERATOR, OPERATOR_BEARER)).thenReturn(new CachedResourceService.Answer(shipyardJson(), null));

        mockMvc.perform(post("/api/navigation/v1/waypoints/{symbol}/shipyard/refresh", SYMBOL)
                        .header("Authorization", OPERATOR_BEARER))
               .andExpect(status().isOk())
               .andExpect(jsonPath("$.symbol").value(SYMBOL));
    }

    private JsonNode shipyardJson() throws Exception {
        return objectMapper.readTree("""
                {"symbol":"X1-FQ86-B29","shipTypes":[]}""");
    }
}
