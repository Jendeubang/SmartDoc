package com.javaee.common.utils;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WeComCryptoUtilTest {

    // 43-char valid Base64 AES key (32 bytes decoded)
    private static final String AES_KEY = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG";

    @Test
    void encryptDecryptAndSignatureRoundTripMatchesWeComSpec() {
        String corpId = "ww1234567890abcdef";
        String token = "smartdoc_callback_token";
        String timestamp = "1766540000";
        String nonce = "987654321";
        String xml = "<xml><ToUserName><![CDATA[ww123]]></ToUserName><FromUserName><![CDATA[zhangsan]]></FromUserName><MsgType><![CDATA[text]]></MsgType><Content><![CDATA[年假几天？]]></Content><MsgId>1001</MsgId></xml>";

        String cipher = WeComCryptoUtil.encrypt(AES_KEY, corpId, xml);
        String sig = WeComCryptoUtil.sign(token, timestamp, nonce, cipher);

        assertThat(WeComCryptoUtil.verifySignature(sig, token, timestamp, nonce, cipher)).isTrue();
        assertThat(WeComCryptoUtil.verifySignature("invalid_sig", token, timestamp, nonce, cipher)).isFalse();

        String decrypted = WeComCryptoUtil.decrypt(AES_KEY, corpId, cipher);
        assertThat(decrypted).isEqualTo(xml);
        assertThat(WeComCryptoUtil.extractXmlTag(decrypted, "FromUserName")).isEqualTo("zhangsan");
        assertThat(WeComCryptoUtil.extractXmlTag(decrypted, "Content")).isEqualTo("年假几天？");
        assertThat(WeComCryptoUtil.extractXmlTag(decrypted, "MsgId")).isEqualTo("1001");
    }

    @Test
    void decryptRejectsMismatchedCorpId() {
        String cipher = WeComCryptoUtil.encrypt(AES_KEY, "ww_real_corp", "hello");
        assertThatThrownBy(() -> WeComCryptoUtil.decrypt(AES_KEY, "ww_other_corp", cipher))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("CorpID");
    }
}
