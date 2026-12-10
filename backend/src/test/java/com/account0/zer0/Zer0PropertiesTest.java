package com.account0.zer0;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Agent standard § Sign-in: no Zer0 issuer = local mode, allowed only on a developer machine. */
class Zer0PropertiesTest {
    @Test void developerMachineRule() {
        assertThat(Zer0Properties.isDeveloperMachine("http://127.0.0.1:3710", null)).isTrue();
        assertThat(Zer0Properties.isDeveloperMachine("http://localhost:3710", "")).isTrue();
        assertThat(Zer0Properties.isDeveloperMachine("http://[::1]:3710", null)).isTrue();
        assertThat(Zer0Properties.isDeveloperMachine("https://localhost:3710", null)).isFalse();
        assertThat(Zer0Properties.isDeveloperMachine("http://account0.example", null)).isFalse();
        assertThat(Zer0Properties.isDeveloperMachine("https://account0.smalltech.in", null)).isFalse();
        assertThat(Zer0Properties.isDeveloperMachine("http://127.0.0.1:3710", "account0")).isFalse();
        assertThat(Zer0Properties.isDeveloperMachine("not a url", null)).isFalse();
    }

    @Test void noIssuerOffADeveloperMachineRefusesToStart() {
        assertThatThrownBy(() -> new Zer0Properties("https://account0.smalltech.in", "", "account0", "", "", "smalltech"))
                .isInstanceOf(IllegalStateException.class).hasMessage(Zer0Properties.NO_ISSUER_REFUSAL);
    }

    @Test void noIssuerOnADeveloperMachineIsLocalMode() {
        Zer0Properties p = new Zer0Properties("http://127.0.0.1:3710", "", "account0", "", "", "smalltech");
        assertThat(p.enabled()).isFalse();
    }

    @Test void anIssuerMakesAnyPublicUrlFine() {
        Zer0Properties p = new Zer0Properties("https://account0.smalltech.in", "https://zer0.smalltech.in", "account0", "s", "", "smalltech");
        assertThat(p.enabled()).isTrue();
    }
}
