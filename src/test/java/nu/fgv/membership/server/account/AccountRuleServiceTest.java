/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package nu.fgv.membership.server.account;

import nu.fgv.membership.server.FakeKeycloakAdmin;
import nu.fgv.membership.server.access.AccessService;
import nu.fgv.membership.server.approval.ApprovalService;
import nu.fgv.membership.server.board.PersonalLinkService;
import nu.fgv.membership.server.config.MembershipProperties;
import nu.fgv.membership.server.external.AppSetting;
import nu.fgv.membership.server.external.AppSettingRepository;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.payment.FeeService;
import nu.fgv.membership.server.payment.HolderContacts;
import nu.fgv.membership.server.payment.PaymentMails;
import nu.fgv.membership.server.payment.PaymentRequestRepository;
import nu.fgv.membership.server.payment.PaymentService;
import nu.fgv.membership.server.payment.PaymentSettings;
import nu.fgv.membership.server.payment.SpexregisterClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.MonthDay;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountRuleServiceTest {

    private final FakeKeycloakAdmin keycloak = new FakeKeycloakAdmin();
    private final AccessService access = mock(AccessService.class);
    private final AccountStatusRepository statuses = mock(AccountStatusRepository.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private AccountRuleService service;

    @BeforeEach
    void setUp() {
        // After the deadline (1 February) of a year the rule applies to
        final Clock clock = Clock.fixed(Instant.parse("2027-03-01T10:00:00Z"), ZoneOffset.UTC);
        final MembershipProperties properties = new MembershipProperties("https://medlem.example",
                new MembershipProperties.Keycloak("http://kc", "fgv", "svc", "secret", "pending-approval", Duration.ofSeconds(5)), null, null, null,
                List.of(), null);
        final PaymentSettings settings = mock(PaymentSettings.class);
        final AppSettingRepository appSettings = mock(AppSettingRepository.class);
        final SpexregisterClient spexregister = mock(SpexregisterClient.class);
        final PaymentRequestRepository requests = mock(PaymentRequestRepository.class);
        final FeeService fees = mock(FeeService.class);
        final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);

        when(settings.paymentDeadline()).thenReturn(MonthDay.of(2, 1));
        when(settings.warningDays()).thenReturn(14);
        when(appSettings.findById(AccountRuleService.FIRST_YEAR)).thenReturn(Optional.of(new AppSetting(AccountRuleService.FIRST_YEAR, "2026")));
        when(spexregister.linksOf(anyList())).thenReturn(Map.of());
        when(jdbc.sql(anyString()).param(anyString(), any()).query(org.mockito.ArgumentMatchers.<RowMapper<Object>>any()).list()).thenReturn(List.of());
        when(statuses.findById(anyString())).thenReturn(Optional.empty());
        when(statuses.findByDisabledReason(DisabledReason.UNPAID)).thenReturn(List.of());
        when(requests.findByAccountIdOrderByCreatedAtDesc(anyString())).thenReturn(List.of());
        when(fees.available(2027)).thenReturn(List.of());

        service = new AccountRuleService(keycloak, spexregister, statuses, access, mock(ApprovalService.class), mock(PaymentService.class),
                requests, fees, mock(PersonalLinkService.class), mock(PaymentMails.class), mock(HolderContacts.class), settings, appSettings,
                properties, jdbc, clock, "https://medlem.example", transactionManager);
    }

    @Test
    void aKeycloakFailureOnOneAccountKeepsWhatWasDoneForTheOthers() {
        final KeycloakUser first = keycloak.addUser("a@fgv.nu", false, true);
        final KeycloakUser second = keycloak.addUser("b@fgv.nu", false, true);

        doThrow(new IllegalArgumentException("Keycloak answered 503")).when(access).setEnabled(AccountRuleService.SYSTEM, second.id(), false);

        final int handled = service.run();

        final ArgumentCaptor<AccountStatus> saved = ArgumentCaptor.forClass(AccountStatus.class);

        assertThat(handled).isEqualTo(1);
        verify(access).setEnabled(AccountRuleService.SYSTEM, first.id(), false);
        verify(statuses).save(saved.capture());
        assertThat(saved.getValue().getAccountId()).isEqualTo(first.id());
        assertThat(saved.getValue().getDisabledReason()).isEqualTo(DisabledReason.UNPAID);
        // Each account was committed or rolled back on its own
        verify(transactionManager, org.mockito.Mockito.atLeast(2)).commit(any());
        verify(transactionManager).rollback(any());
    }

    @Test
    void paidAccountsAreEnabledOneByOneAndTheirStatusIsSaved() {
        final KeycloakUser paid = keycloak.addUser("c@fgv.nu", false, true);
        final AccountStatus status = new AccountStatus(paid.id(), Instant.EPOCH);

        status.disabled(DisabledReason.UNPAID, Instant.EPOCH);
        status.exempt(java.time.LocalDate.of(2027, 12, 31), "test", Instant.EPOCH);
        when(statuses.findByDisabledReason(DisabledReason.UNPAID)).thenReturn(List.of(status));

        assertThat(service.enablePaid()).isEqualTo(1);
        verify(access).setEnabled(AccountRuleService.SYSTEM, paid.id(), true);
        verify(statuses).save(eq(status));
        assertThat(status.getDisabledReason()).isNull();
    }
}
