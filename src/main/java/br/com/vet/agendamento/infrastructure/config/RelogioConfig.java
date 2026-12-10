package br.com.vet.agendamento.infrastructure.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.ZoneId;

/**
 * Relógio da aplicação fixado no fuso do consultório.
 *
 * As imagens JRE rodam em UTC por padrão; sem isso, as regras de "mesmo dia"
 * e "horário já passado" usariam o relógio do servidor (UTC) e divergiriam
 * do horário local do tutor.
 */
@Configuration
public class RelogioConfig {

    public static final String ZONA_PADRAO = "America/Sao_Paulo";

    @Bean
    public Clock relogio(@Value("${app.timezone:" + ZONA_PADRAO + "}") String timezone) {
        return Clock.system(ZoneId.of(timezone));
    }
}
