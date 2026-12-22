# 채널을 삭제해도 첨부 이미지 기록이 남은 이유

채널 하나를 지우자 게시글 두 개는 사라졌는데, 그중 한 글에 첨부한 이미지 두 건은 MySQL에 남았다. 같은 채널을 다른 채널과 함께 지우면 이미지까지 사라졌다.

[기존 코드](https://github.com/0Chord/remember/blob/abc43248954d75a3e6d5974a69c7ceaf510a5de7/src/backend/community-service/src/main/java/harmony/communityservice/board/board/adapter/out/persistence/BoardCommandPersistenceAdapter.java#L40-L67)에서 단일 채널 삭제와 여러 채널 삭제의 순서가 달랐다. [이미지 삭제 쿼리](./src/main/java/harmony/communityservice/board/board/adapter/out/persistence/BoardCommandRepository.java#L20-L28)는 게시글 테이블에서 해당 채널의 글을 찾는다. 게시글부터 지우면 서브쿼리가 빈 결과를 반환한다.

[수정한 코드](./src/main/java/harmony/communityservice/board/board/adapter/out/persistence/BoardCommandPersistenceAdapter.java#L40-L65)는 단일 채널도 여러 채널과 같은 경로로 처리한다. 댓글과 이모지 정리에 필요한 게시글 ID를 먼저 읽고, 같은 트랜잭션에서 이미지 기록과 게시글을 차례로 삭제한다.

## MySQL 8.4에서 확인한 결과

A에는 이미지가 두 장인 글과 이미지가 없는 글을 넣었다. B와 C에는 한 장씩 첨부한 글을 하나씩 넣었다. 매 테스트마다 처음 상태로 시작했다.

| 지운 채널 | 삭제할 이미지 | 수정 전 남은 대상 이미지 | 수정 후 남은 대상 이미지 | 유지된 채널 |
| --- | ---: | ---: | ---: | --- |
| A | 2건 | 2건 | 0건 | B, C |
| A와 B | 3건 | 0건 | 0건 | C |

[통합 테스트](./src/test/java/harmony/communityservice/board/board/application/service/ChannelBoardImageDeletionTest.java#L64-L147)에서 같은 삭제를 두 번 요청하고 남아 있는 게시글과 이미지의 ID를 대조했다. 삭제할 게시글에 테스트용 외래 키를 걸자 게시글 삭제가 실패했다. 서비스 트랜잭션이 끝난 뒤 다시 조회하니 먼저 지운 이미지 기록도 복구돼 게시글 4개와 이미지 4건이 그대로였다.

테스트 범위는 MySQL의 `board`와 `image` 테이블이다. 외부 스토리지의 파일 삭제는 다루지 않는다.

## 실행

JDK 17과 Gradle 8.2를 사용했다. Docker를 실행하고 아래 명령을 저장소 최상위에서 실행하면 Testcontainers가 MySQL 8.4를 띄운다. 이 테스트에는 비공개 설정이나 별도 DB가 필요 없다.

```sh
cd src/backend/community-service
gradle test --tests '*ChannelBoardImageDeletionTest'
```

| 같은 테스트를 실행한 버전 | 결과 |
| --- | --- |
| [테스트 추가](https://github.com/0Chord/remember/commit/39210c8bc9969be115510a95629dc7ace567011b) | 7개 중 2개 실패. 단일 채널을 삭제한 뒤 이미지 ID 11, 12가 남았다. |
| [삭제 순서 수정](https://github.com/0Chord/remember/commit/fcfb9a056cbd139c792920a3ee9e4b7cc4276a4d) | 7개 모두 통과 |
