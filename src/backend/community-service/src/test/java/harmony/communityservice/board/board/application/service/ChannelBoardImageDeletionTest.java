package harmony.communityservice.board.board.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import harmony.communityservice.board.board.adapter.out.persistence.BoardEntity;
import harmony.communityservice.board.board.application.port.in.DeleteChannelBoardsUseCase;
import harmony.communityservice.board.board.application.port.in.DeleteChannelsBoardsUseCase;
import harmony.communityservice.board.board.application.port.out.DeleteChannelBoardsPort;
import harmony.communityservice.board.board.application.port.out.DeleteChannelsBoardsPort;
import harmony.communityservice.board.board.domain.Board.BoardId;
import harmony.communityservice.common.annotation.PersistenceAdapter;
import harmony.communityservice.common.service.FileConverter;
import harmony.communityservice.guild.channel.domain.Channel.ChannelId;
import harmony.communityservice.guild.guild.application.port.in.LoadGuildReadUseCase;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:tc:mysql:8.4:///harmony",
        "spring.datasource.driver-class-name=org.testcontainers.jdbc.ContainerDatabaseDriver",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = ChannelBoardImageDeletionTest.Persistence.class)
class ChannelBoardImageDeletionTest {

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = BoardEntity.class)
    @EnableJpaRepositories(basePackageClasses = BoardEntity.class)
    @ComponentScan(basePackageClasses = BoardEntity.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(PersistenceAdapter.class))
    @Import(BoardCommandService.class)
    static class Persistence {
    }

    @MockBean FileConverter fileConverter;
    @MockBean LoadGuildReadUseCase guildReader;

    @Autowired JdbcTemplate jdbc;
    @Autowired DeleteChannelBoardsPort single;
    @Autowired DeleteChannelsBoardsPort multiple;
    @Autowired DeleteChannelBoardsUseCase singleService;
    @Autowired DeleteChannelsBoardsUseCase multipleService;

    @BeforeEach
    void createBoardsAndImages() {
        jdbc.update("""
                insert into board (board_id, channel_id, writer_id, writer_name, writer_profile, title, content, version)
                values (101, 1, 1, 'writer', 'profile', 'two images', 'text', 0),
                       (102, 1, 1, 'writer', 'profile', 'no image', 'text', 0),
                       (201, 2, 1, 'writer', 'profile', 'one image', 'text', 0),
                       (301, 3, 1, 'writer', 'profile', 'unrelated', 'text', 0)
                """);
        jdbc.update("""
                insert into image (image_id, board_id, image_url)
                values (11, 101, 'first'), (12, 101, 'second'), (21, 201, 'third'), (31, 301, 'keep')
                """);
        assertOriginalRows();
    }

    @AfterEach
    void clearRows() {
        jdbc.update("delete from image");
        jdbc.update("delete from board");
    }

    @Test
    void deleteOneChannelKeepsOtherChannelsIntact() {
        List<BoardId> ids = single.deleteChannelBoards(ChannelId.make(1L));

        assertThat(ids).extracting(BoardId::getId).containsExactlyInAnyOrder(101L, 102L);
        assertThat(boards()).containsExactly(201L, 301L);
        assertThat(images()).containsExactly(21L, 31L);
    }

    @Test
    void deleteTwoChannelsKeepsOnlyTheThirdChannel() {
        List<BoardId> ids = multiple.deleteInChannels(List.of(ChannelId.make(1L), ChannelId.make(2L)));

        assertThat(ids).extracting(BoardId::getId).containsExactlyInAnyOrder(101L, 102L, 201L);
        assertThat(boards()).containsExactly(301L);
        assertThat(images()).containsExactly(31L);
    }

    @Test
    void emptyOrUnknownChannelLeavesAllRowsAlone() {
        assertThat(multiple.deleteInChannels(List.of())).isEmpty();
        assertThat(single.deleteChannelBoards(ChannelId.make(99L))).isEmpty();
        assertOriginalRows();
    }

    @ParameterizedTest(name = "채널 {0}개 삭제 후 재요청")
    @ValueSource(ints = {1, 2})
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void serviceCommitsBothDeletesAndToleratesRetry(int channels) {
        List<Long> keptBoards = channels == 1 ? List.of(201L, 301L) : List.of(301L);
        List<Long> keptImages = channels == 1 ? List.of(21L, 31L) : List.of(31L);
        for (int attempt = 1; attempt <= 2; attempt++) {
            deleteThroughService(channels);
            assertThat(boards()).as("게시글, 요청 %d회", attempt).isEqualTo(keptBoards);
            assertThat(images()).as("첨부 이미지, 요청 %d회", attempt).isEqualTo(keptImages);
            assertThat(jdbc.queryForObject("""
                    select count(*) from image i left join board b on b.board_id = i.board_id
                    where b.board_id is null
                    """, Long.class)).isZero();
        }
    }

    @ParameterizedTest(name = "채널 {0}개 삭제 중 게시글 삭제 실패")
    @ValueSource(ints = {1, 2})
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void boardDeleteFailureRollsBackImageDeletion(int channels) {
        jdbc.execute("""
                create table board_hold (
                    board_id bigint primary key,
                    constraint fk_hold_board foreign key (board_id) references board (board_id)
                )
                """);
        try {
            jdbc.update("insert into board_hold (board_id) values (101)");
            assertThatThrownBy(() -> deleteThroughService(channels))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("fk_hold_board");
            assertOriginalRows();
        } finally {
            jdbc.execute("drop table board_hold");
        }
    }

    private void deleteThroughService(int channels) {
        if (channels == 1) {
            singleService.deleteChannelBoards(1L);
        } else {
            multipleService.deleteInChannels(List.of(ChannelId.make(1L), ChannelId.make(2L)));
        }
    }

    private void assertOriginalRows() {
        assertThat(boards()).containsExactly(101L, 102L, 201L, 301L);
        assertThat(images()).containsExactly(11L, 12L, 21L, 31L);
    }

    private List<Long> boards() {
        return jdbc.queryForList("select board_id from board order by board_id", Long.class);
    }

    private List<Long> images() {
        return jdbc.queryForList("select image_id from image order by image_id", Long.class);
    }
}
