-- V12: 사진 업로드를 DB 트랜잭션 밖에서 하기 위한 예약 표시.
-- null = 업로드가 끝났거나 예약을 쓰지 않은 attempt(기존 행 포함). 값이 있으면 업로드 중이며, 그 시각이 지나면 중단된 것으로 본다.
alter table auth_attempt
    add column upload_lease_until timestamptz;

create index ix_auth_attempt_upload_lease
    on auth_attempt (upload_lease_until)
    where upload_lease_until is not null;
