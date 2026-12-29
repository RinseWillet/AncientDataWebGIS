package com.webgis.ancientdata.utils;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.logging.Level;
import java.util.logging.Logger;

public class JwtKeyGenerator {
    private static final Logger logger = Logger.getLogger(JwtKeyGenerator.class.getName());

    public static void main(String[] args) throws NoSuchAlgorithmException {
        KeyGenerator generator = KeyGenerator.getInstance("HmacSHA256");
        generator.init(256);
        SecretKey key = generator.generateKey();
        String secret = Base64.getEncoder().encodeToString(key.getEncoded());
        logger.log(Level.INFO, "Generated Secret Key: {0}", secret);
    }
}
