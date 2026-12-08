package com.pedidos360.rabbit_admin;

import com.pedidos360.rabbit_admin.service.RabbitAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Seguridad del administrador de RabbitMQ: sin token 401, rol Cliente 403, rol Admin permitido. */
@SpringBootTest(classes = RabbitAdminApplication.class)
@AutoConfigureMockMvc
class RabbitAdminSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AmqpAdmin amqpAdmin;

    @MockBean
    private RabbitAdminService rabbitAdminService;

    @MockBean
    private JwtDecoder jwtDecoder;

    @Test
    void cuandoSinToken_entoncesRetornaUnauthorized() throws Exception {
        mockMvc.perform(get("/api/admin/rabbit/queues"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void cuandoRolCliente_entoncesRetornaForbidden() throws Exception {
        mockMvc.perform(post("/api/admin/rabbit/queues")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"q.prueba\"}")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_Cliente"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void cuandoRolAdmin_entoncesPermiteListarColas() throws Exception {
        mockMvc.perform(get("/api/admin/rabbit/queues")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_Admin"))))
                .andExpect(status().isOk());
    }
}
