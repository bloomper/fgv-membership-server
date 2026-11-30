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

package nu.fgv.membership.server.payment;

import nu.fgv.membership.server.external.AppSetting;
import nu.fgv.membership.server.external.AppSettingRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * What admins set (spec 5.8): FGV's Swish number and bank account, who is told about payments, and how long an open
 * request waits before the payer is reminded. A value that has been set here wins; otherwise the configuration's value
 * is used, so a fresh install works from its environment alone.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class PaymentSettings {

    public static final String SWISH_NUMBER = "payment.swish-number";
    public static final String BANKGIRO = "payment.bankgiro";
    public static final String BANK_ACCOUNT = "payment.bank-account";
    public static final String PAYEE_NAME = "payment.payee-name";
    public static final String REMINDER_DAYS = "payment.reminder-days";
    public static final String NOTIFY_RECIPIENTS = "notify.recipients";
    public static final String PAYMENT_DEADLINE = "accounts.payment-deadline";
    public static final String WARNING_DAYS = "accounts.warning-days";
    /**
     * Accounts without a membership for the year are disabled from this day (spec 5.14)
     */
    public static final java.time.MonthDay DEFAULT_PAYMENT_DEADLINE = java.time.MonthDay.of(3, 31);
    public static final int DEFAULT_WARNING_DAYS = 14;

    private final PaymentProperties defaults;
    private final AppSettingRepository stored;
    private final List<String> defaultRecipients;
    private final String defaultBankgiro;

    @Autowired
    public PaymentSettings(final PaymentProperties defaults, final AppSettingRepository stored,
                           @Value("${membership.registration.notify-recipients:}") final List<String> defaultRecipients,
                           @Value("${membership.payment.bankgiro:}") final String defaultBankgiro) {
        this.defaults = defaults;
        this.stored = stored;
        this.defaultRecipients = defaultRecipients;
        this.defaultBankgiro = defaultBankgiro;
    }

    /**
     * Settings that come from the configuration only, for tests.
     */
    public static PaymentSettings fixed(final PaymentProperties defaults, final List<String> recipients) {
        return new PaymentSettings(defaults, null, recipients, "");
    }

    /**
     * @param swishNumber  FGV's Swish number
     * @param bankgiro     FGV's bankgiro (payments are made to it with the reference as message)
     * @param bankAccount  the bank account shown for transfers; a direct bank transfer is allowed but may not be used
     * @param payeeName    the payee's name
     * @param reminderDays days an open request waits before the payer is reminded once
     * @param recipients   who is emailed about payments and new registrations
     * @param paymentDeadline the day each year from which accounts without a membership are disabled, as {@code --MM-dd}
     * @param warningDays  how many days before the deadline they are warned
     */
    public record Values(String swishNumber, String bankgiro, String bankAccount, String payeeName, int reminderDays,
                         List<String> recipients, String paymentDeadline, int warningDays) {
    }

    public String swishNumber() {
        return get(SWISH_NUMBER).orElse(defaults.swishNumber());
    }

    public String bankgiro() {
        return get(BANKGIRO).orElse(defaultBankgiro);
    }

    public String bankAccount() {
        return get(BANK_ACCOUNT).orElse(defaults.bankAccount());
    }

    public String payeeName() {
        return get(PAYEE_NAME).orElse(defaults.payeeName());
    }

    public Duration reminderAfter() {
        return get(REMINDER_DAYS).map(days -> Duration.ofDays(Integer.parseInt(days))).orElse(defaults.reminderAfter());
    }

    public String qrUrl() {
        return defaults.qrUrl();
    }

    public String membershipType() {
        return defaults.membershipType();
    }

    /**
     * @return the day each year from which accounts without a membership that counts are disabled (spec 5.14)
     */
    public java.time.MonthDay paymentDeadline() {
        return get(PAYMENT_DEADLINE).map(java.time.MonthDay::parse).orElse(DEFAULT_PAYMENT_DEADLINE);
    }

    /**
     * @return how many days before the payment deadline the warning is sent
     */
    public int warningDays() {
        return get(WARNING_DAYS).map(Integer::parseInt).orElse(DEFAULT_WARNING_DAYS);
    }

    /**
     * @param deadline    the payment deadline, as {@code --MM-dd} or {@code MM-dd}; null or empty for the default
     * @param warningDays 1 to 90; null for the default
     */
    @Transactional
    public Values saveAccountRule(final String deadline, final Integer warningDays) {
        if (deadline != null && !deadline.isBlank()) {
            final String value = deadline.strip().startsWith("--") ? deadline.strip() : "--" + deadline.strip();

            try {
                java.time.MonthDay.parse(value);
            } catch (final java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException(deadline + " is not a day and month (MM-dd)");
            }
            put(PAYMENT_DEADLINE, value);
        } else {
            put(PAYMENT_DEADLINE, null);
        }
        if (warningDays != null && (warningDays < 1 || warningDays > 90)) {
            throw new IllegalArgumentException("Warn 1 to 90 days before the deadline");
        }
        put(WARNING_DAYS, warningDays == null ? null : String.valueOf(warningDays));
        return values();
    }

    /**
     * @return who is emailed about payments; the people who register are the same
     */
    public List<String> notifyRecipients() {
        return get(NOTIFY_RECIPIENTS).map(PaymentSettings::split).orElse(split(String.join(",", defaultRecipients)));
    }

    @Transactional(readOnly = true)
    public Values values() {
        return new Values(swishNumber(), bankgiro(), bankAccount(), payeeName(), Math.toIntExact(reminderAfter().toDays()), notifyRecipients(),
                paymentDeadline().toString(), warningDays());
    }

    /**
     * @param reminderDays between 1 and 60
     * @param recipients   email addresses, comma or line separated
     */
    @Transactional
    public Values save(final String swishNumber, final String bankgiro, final String bankAccount, final String payeeName, final int reminderDays, final String recipients) {
        if (reminderDays < 1 || reminderDays > 60) {
            throw new IllegalArgumentException("Remind after 1 to 60 days");
        }
        for (final String address : split(recipients)) {
            if (!address.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
                throw new IllegalArgumentException(address + " is not an email address");
            }
        }
        put(SWISH_NUMBER, swishNumber);
        put(BANKGIRO, bankgiro);
        put(BANK_ACCOUNT, bankAccount);
        put(PAYEE_NAME, payeeName);
        put(REMINDER_DAYS, String.valueOf(reminderDays));
        put(NOTIFY_RECIPIENTS, String.join(",", split(recipients)));
        return values();
    }

    private Optional<String> get(final String name) {
        return stored == null ? Optional.empty() : stored.findById(name).map(AppSetting::getValue).filter(value -> !value.isBlank());
    }

    private void put(final String name, final String value) {
        if (value == null || value.isBlank()) {
            stored.findById(name).ifPresent(stored::delete);
        } else {
            stored.save(new AppSetting(name, value.strip()));
        }
    }

    static List<String> split(final String text) {
        return text == null ? List.of() : Arrays.stream(text.split("[,;\\s]+")).map(String::strip).filter(address -> !address.isEmpty()).toList();
    }
}
