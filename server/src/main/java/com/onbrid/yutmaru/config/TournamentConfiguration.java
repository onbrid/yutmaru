package com.onbrid.yutmaru.config;

import com.onbrid.yutmaru.tournament.InMemoryTournamentRepository;
import com.onbrid.yutmaru.tournament.TournamentRepository;
import com.onbrid.yutmaru.tournament.TournamentService;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.api.GameService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
public class TournamentConfiguration {
    @Bean
    @Profile("!db")
    TournamentRepository inMemoryTournamentRepository() {
        return new InMemoryTournamentRepository();
    }

    @Bean
    TournamentService tournamentService(TournamentRepository repository, GameRepository games, GameService gameService) {
        return new TournamentService(repository, games, gameService);
    }
}
