package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.support.UserAgentParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class UserAgentParserTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\r\n"})
    void returnsUnknownForNullOrBlankInput(String userAgent) {
        UserAgentParser.ParsedUserAgent parsed = UserAgentParser.parse(userAgent);

        assertThat(parsed).isEqualTo(UserAgentParser.UNKNOWN);
        assertThat(parsed.deviceType()).isEqualTo(UserAgentParser.DEVICE_UNKNOWN);
        assertThat(parsed.browserType()).isEqualTo(UserAgentParser.BROWSER_UNKNOWN);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36 | DESKTOP | CHROME",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36 Edg/126.0.0.0 | DESKTOP | EDGE",
            "Mozilla/5.0 (X11; Linux x86_64; rv:127.0) Gecko/20100101 Firefox/127.0 | DESKTOP | FIREFOX",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Safari/605.1.15 | DESKTOP | SAFARI",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 MicroMessenger/3.9.10 | DESKTOP | WECHAT",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1 | MOBILE | SAFARI",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/126.0.0.0 Mobile/15E148 Safari/604.1 | MOBILE | CHROME",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) FxiOS/127.0 Mobile/15E148 Safari/605.1.15 | MOBILE | FIREFOX",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) EdgiOS/126.0 Mobile/15E148 Safari/605.1.15 | MOBILE | EDGE",
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36 | MOBILE | CHROME",
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36 EdgA/126.0.0.0 | MOBILE | EDGE",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148 MicroMessenger/8.0.49 | MOBILE | WECHAT",
            "Mozilla/5.0 (iPad; CPU OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1 | TABLET | SAFARI",
            "Mozilla/5.0 (Linux; Android 14; SM-X910) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36 | TABLET | CHROME",
            "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html) | BOT | OTHER",
            "Mozilla/5.0 (Linux; Android 6.0.1; Nexus 5X) AppleWebKit/537.36 (compatible; Googlebot/2.1) | BOT | OTHER",
            "Baiduspider/2.0 | BOT | OTHER",
            "curl/8.7.1 | BOT | CURL",
            "curl | BOT | CURL",
            "wrk/4.2.0 | BOT | WRK",
            "wrk | BOT | WRK",
            "python-requests/2.32.3 | BOT | OTHER",
            "DouyinApp/29.0 | UNKNOWN | OTHER",
            "CI-Smoke-Test/1.0 | UNKNOWN | OTHER",
            "MicroMessenger/8.0 | UNKNOWN | WECHAT"
    })
    void parsesCommonUserAgentsIntoLowCardinalityDimensions(
            String userAgent,
            String expectedDevice,
            String expectedBrowser
    ) {
        UserAgentParser.ParsedUserAgent parsed = UserAgentParser.parse(userAgent);

        assertThat(parsed.deviceType()).isEqualTo(expectedDevice);
        assertThat(parsed.browserType()).isEqualTo(expectedBrowser);
    }

    @Test
    void handlesOverlengthUserAgentWithoutThrowing() {
        String hugeUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/126.0.0.0 " + "x".repeat(4096);

        UserAgentParser.ParsedUserAgent parsed = UserAgentParser.parse(hugeUa);

        assertThat(parsed.deviceType()).isEqualTo(UserAgentParser.DEVICE_DESKTOP);
        assertThat(parsed.browserType()).isEqualTo(UserAgentParser.BROWSER_CHROME);
    }
}
