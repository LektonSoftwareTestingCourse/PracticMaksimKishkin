package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.mappers.CardPersistenceMapper;
import org.mapstruct.factory.Mappers;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration
public class MapperConfig {

    @Bean
    public CardPersistenceMapper cardPersistenceMapper() {
        return Mappers.getMapper(CardPersistenceMapper.class);
    }
}
