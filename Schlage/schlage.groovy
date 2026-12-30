/**
 *  Schlage WiFi Locks Support for Hubitat
 *  Schwark Satyavolu
 *
 *  Forked from https://github.com/schwark/hubitat-schlage (MIT License, see LICENSE)
 *  and maintained in https://github.com/bdwilson/hubitat/tree/master/Schlage
 *
 *  1.1.0 - Detect WiFi locks from the API's devicetypeId (e.g. be489wifi2 / be489wb2
 *          for 2nd-gen Encode) instead of a case-sensitive modelName match, which
 *          failed (or threw on a missing modelName) for newer locks and sent them
 *          down the bridge-only "changelockstate" path. Adds Arrive (be459),
 *          Sense Pro (be889) and Selene locks to the WiFi list, maps every
 *          lockState value (deadlocked/passage mode/jammed), falls back to the
 *          other lock method when one is rejected, and only reports a new lock
 *          state once the cloud accepts the command.
 *          Fixes "No such property: name for class: java.util.LinkedHashMap$Entry"
 *          when a log entry matched a known user or access code, which aborted the
 *          refresh so only the first locks on the account were created. One
 *          failing lock no longer stops the others from refreshing. Tracks
 *          activity logs per lock (logs were re-reported every minute with more
 *          than one lock), prints them oldest first, and knows all of pyschlage's
 *          log event codes (e.g. 41 "Reset source" was logged as "null").
 *          Get Codes now fills the lock device's lockCodes/codeLength/maxCodes.
 *          Debug logging no longer prints the Schlage password, login/lock
 *          tokens, emails or access codes.
 *          Separate, configurable polling intervals for lock state/activity
 *          (default 1 min) and access codes (default 1 hour). Logs in only
 *          when the token is about to expire instead of rebuilding the SRP
 *          handshake on every poll, and stores a hash of the credentials
 *          instead of the password itself.
 *          Health: new "Schlage WiFi Lock" child driver (falls back to Generic
 *          Component Lock if not installed) with healthStatus online/offline,
 *          healthReason, battery and ping(); a lastUpdate data value; login,
 *          lock-state and access-code success/failure tracking shown on the
 *          app page and in the app label. Schlage login failures are now
 *          reported instead of silently swallowed, and a rejected (401) token
 *          forces a fresh login.
 *          Fixes logins failing with "Incorrect username or password" from the
 *          last Sunday of December until Jan 1: the signed timestamp used the
 *          week-based year (YYYY). Failed logins now back off (1-30 min).
 *          Polling intervals moved to each lock's device Preferences (the
 *          Schlage WiFi Lock driver schedules its own polls of that lock only);
 *          the app re-syncs the account hourly, re-checks health every 5 min
 *          and polls Generic Component Lock devices itself.
 *          Device-type and lockState handling ported from pyschlage
 *          (https://github.com/dknowles2/pyschlage, Apache-2.0).
 *
 */

import hubitat.helper.InterfaceUtils
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.InvalidKeyException
import java.util.Random
import java.util.Date
import java.text.SimpleDateFormat
import java.util.TimeZone
import java.security.MessageDigest
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovyx.net.http.HttpResponseException
import java.time.ZoneId
import java.net.URLEncoder
import java.time.Instant


// https://github.com/aws/amazon-cognito-identity-js/blob/master/src/AuthenticationHelper.js#L22
def n_hex() { 'FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1' + '29024E088A67CC74020BBEA63B139B22514A08798E3404DD' + \
        'EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245' + 'E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED' + \
        'EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D' + 'C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F' + \
        '83655D23DCA3AD961C62F356208552BB9ED529077096966D' + '670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B' + \
        'E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9' + 'DE2BCBF6955817183995497CEA956AE515D2261898FA0510' + \
        '15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64' + 'ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7' + \
        'ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B' + 'F12FFA06D98A0864D87602733EC86A64521F2B18177B200C' + \
        'BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31' + '43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF' }
// https://github.com/aws/amazon-cognito-identity-js/blob/master/src/AuthenticationHelper.js#L49
def g_hex() { '2' }
def info_bits()  { 'Caldera Derived Key'.getBytes('utf-8') }
def NEW_PASSWORD_REQUIRED_CHALLENGE() { 'NEW_PASSWORD_REQUIRED' }
def PASSWORD_VERIFIER_CHALLENGE() { 'PASSWORD_VERIFIER' }
def API_KEY() { 'hnuu9jbbJr7MssFDWm5nU2Z7nG5Q5rxsaqWsE7e9' }
def BASE_URI() { 'https://api.allegion.yonomi.cloud/v1' }
def POOL_ID() { '2zhrVs9d4' }
def CLIENT_ID() { 't5836cptp2s1il0u9lki03j5' }
def CLIENT_SECRET() { '1kfmt18bgaig51in4j4v1j3jbe7ioqtjhle5o6knqc5dat0tpuvo' }
def POOL_REGION() { 'us-west-2' }
def SERVICE_NAME() { 'cognito-idp' }
def TIMEOUT() { 60 }
// Activity log event codes (from pyschlage's LOG_EVENT_TYPES)
def LOG_MESSAGES() {
    [
        '-1': "Unknown",
        '0': "Unknown",
        '1': "Locked by keypad",
        '2': "Unlocked by keypad",
        '3': "Locked by thumbturn",
        '4': "Unlocked by thumbturn",
        '5': "Locked by 1-touch locking",
        '6': "Locked by mobile device",
        '7': "Unlocked by mobile device",
        '8': "Locked by time",
        '9': "Unlocked by time",
        '10': "Lock jammed",
        '11': "Keypad disabled invalid code",
        '12': "Forced entry detected",
        '13': "Reserved for power up",
        '14': "Access code user added",
        '15': "Access code user deleted",
        '16': "Mobile user added",
        '17': "Mobile user deleted",
        '18': "Admin privilege added",
        '19': "Admin privilege deleted",
        '20': "Firmware updated",
        '21': "Low battery indicated",
        '22': "Batteries replaced",
        '23': "Forced entry alarm silenced",
        '24': "All logs cleared",
        '25': "Locked by remote",
        '26': "Unlocked by remote",
        '27': "Hall sensor comm error",
        '28': "FDR failed",
        '29': "Critical battery state",
        '30': "All access code deleted",
        '31': "Reserved for future",
        '32': "Firmware update failed",
        '33': "Bluetooth firmware download failed",
        '34': "WiFi firmware download failed",
        '35': "Keypad disconnected",
        '36': "WiFi AP disconnect",
        '37': "WiFi host disconnect",
        '38': "WiFi AP connect",
        '39': "WiFi host connect",
        '40': "User DB failure",
        '41': "Reset source",
        '42': "WiFi power policy updated",
        '43': "WiFi enter roaming",
        '44': "WiFi exit roaming",
        '45': "WiFi host connect error",
        '46': "Watchdog checking fail",
        '47': "Locked by scheduled locking",
        '48': "Passage mode activated",
        '49': "Passage mode deactivated",
        '51': "Activity alarm triggered",
        '52': "Unlocked by Apple key",
        '53': "Locked by Apple key",
        '54': "Motor jammed on fail",
        '55': "Motor jammed off fail",
        '56': "Motor jammed retries exceeded",
        '57': "Thread disconnected",
        '58': "Thread connected",
        '59': "Locked by UWB",
        '60': "Unlocked by UWB",
        '61': "UWB antenna disconnected",
        '62': "Lock lost accurate time",
        '64': "Deadlocked by keypad",
        '65': "Deadlocked by mobile device",
        '66': "Deadlocked by key fob",
        '67': "Deadlocked by keypad NFC",
        '68': "Unlocked by inside push button",
        '69': "Locked by inside push button",
        '70': "Unlocked by inside lever",
        '71': "Door opened",
        '72': "Door closed",
        '73': "Door position sensor faulty",
        '74': "Locked by key fob",
        '75': "Unlocked by key fob",
        '76': "Unlocked by mechanical key",
        '78': "Key fob user added",
        '79': "Key fob user updated",
        '80': "Key fob user deleted",
        '81': "Locked by linked lock",
        '82': "Unlocked by linked lock",
        '83': "Deadlocked by linked lock",
        '84': "Linked lock paired",
        '85': "Linked lock unpaired",
        '255': "History cleared"
    ]
}
// devicetypeId prefixes of locks that talk to the Schlage cloud directly over WiFi.
// The full devicetypeId adds a transport suffix (ble/wifi/wb) and, on newer
// hardware, a generation number: be489wifi, be489wb2, be489wifi2, be489wb3, ...
// Anything else (e.g. Sense be479) is reached through a bridge.
def WIFI_DEVICE_TYPES() { ['be459', 'be489', 'be499', 'fe789', 'be889', 'gselent', 'gselsec', 'sselent', 'sselsec'] }
// lockState values: -1 invalid, 0 unlocked, 1 locked, 2 jammed, 3 unknown,
// 4 motor jammed, 5 passage mode, 6 deadlocked
def LOCKED_STATES() { [1, 6] }
def UNLOCKED_STATES() { [0, 5] }
def JAMMED_STATES() { [2, 4] }
def DEFAULT_UUID() { /[0-9a-f]{8}\-[f0]{4}\-[f0]{4}\-[f0]{4}\-[f0]{12}/ }


def version() {"1.1.0"}
def appVersion() { return version() }
def appName() { return "Schlage WiFi Locks" }

definition(
    name: "${appName()}",
    namespace: "schwark",
    author: "Schwark Satyavolu",
    description: "This adds support for Schlage WiFi Locks",
    category: "Convenience",
    iconUrl: "https://play-lh.googleusercontent.com/7IH82e5JiqI2_a9oWndaDyBETXtV45a-QhW_0f-ekADl6W2A3Q0u_vEWQHfQF0D-Flg=w600-h300-pc0xffffff-pd",
    iconX2Url: "https://play-lh.googleusercontent.com/7IH82e5JiqI2_a9oWndaDyBETXtV45a-QhW_0f-ekADl6W2A3Q0u_vEWQHfQF0D-Flg=w600-h300-pc0xffffff-pd",
    singleInstance: true,
    importUrl: "https://raw.githubusercontent.com/bdwilson/hubitat/refs/heads/claude/bold-ride-xl6e1k/Schlage/schlage.groovy"
)

preferences {
    page(name: "mainPage")
    //page(name: "configPage")
}

def AWSSRP(username, password, pool_id, client_id, pool_region=null,
                client='cognito-idp', client_secret=null) {
    def result = [:]
    result.username = username
    result.password = password
    result.pool_id = pool_id
    result.client_id = client_id
    result.client_secret = client_secret
    result.client = client
    result.pool_region = pool_region
    result.big_n = hex_to_long(n_hex())
    result.g = hex_to_long(g_hex())
    result.k = hex_to_long(hex_hash('00' + n_hex() + '0' + g_hex()))
    result.small_a_value = generate_random_small_a(result)
    //result.small_a_value = hex_to_long("e1f972ab6dfd40f89b3163b2aad41608261bbc7a12e95e4a0b44dc0aefa190d0ba53cb3bea2cbb22db33fa3e2992ea759bc0c3dc60e56b0d33bb2202151d0ae8aea4c7c543c00769822a50e7f653c60649c8ad32399671988ba69ee4a1b4b259a8569efb168e96e852e249b6fe5bbea249bf0e98748d895f15f06a4002367c3e")
    result.large_a_value = calculate_a(result)
    return result
}

def byte[] byteRange(biBytes, start, end) {
    byte[] result = new byte[end-start]
    for(i = 0; i < result.length; i++) result[i] = biBytes[start+i]
    return result
}

def concat_bytes(byte[]... arrs) {
    count = 0
    for(i = 0; i < arrs.length; i++) {
        count = count + arrs[i].length
    }
    byte[] result = new byte[count]
    current = 0
    for(i = 0; i < arrs.length; i++) {
        for(j = 0; j < arrs[i].length; j++) {
            result[current] = arrs[i][j]
            current = current + 1
        }
    }
    return result
}

def bytesFromHexString(String src) {
    /*
    byte[] biBytes = new BigInteger("10" + src.replaceAll("\\s", ""), 16).toByteArray();
    return byteRange(biBytes, 1, biBytes.length)
    */
    return src.decodeHex()
}

def hmac_sha256(secretKey, data) {
try {
    if(secretKey instanceof String) secretKey = secretKey.getBytes('utf-8')
    if(data instanceof String) data = data.getBytes('utf-8')
    Mac mac = Mac.getInstance("HmacSHA256")
    SecretKeySpec secretKeySpec = new SecretKeySpec(secretKey, "HmacSHA256")
    mac.init(secretKeySpec)
    return mac.doFinal(data)
} catch (InvalidKeyException e) {
    throw new RuntimeException("Invalid key exception while converting to HMac SHA256")
}
}

def hash_sha256(buf) {
    //"""AuthenticationHelper.hash"""
    return MessageDigest.getInstance("SHA-256").digest(buf).encodeHex().toString().padLeft(64, '0')
}

def hex_hash(hex_string) {
    return hash_sha256(hex_string.decodeHex())
}

def hex_to_long(hex_string) {
    return new BigInteger(hex_string, 16)
}

def long_to_hex(long_num) {
    return long_num.toString(16)
}

def get_random(nbytes) {
    def byt = new byte[nbytes]
    new Random().nextBytes(byt)
    return new BigInteger(byt)
}

def pad_hex(long_int) {
    /*
    Converts a Long integer (or hex string) to hex format padded with zeroes for hashing
    :param {Long integer|String} long_int Number or string to pad.
    :return {String} Padded hex string.
    */
    if (long_int instanceof String) 
        hash = long_int 
    else if (long_int instanceof BigInteger) 
            hash = long_int.toString(16) 
    else hash = new BigInteger(long_int).toString(16) 

    if (hash.length() % 2 == 1) hash = '0'+hash
    else if ('89ABCDEFabcdef'.contains(hash.substring(0,1))) hash = '00' + hash
    return hash
}


def compute_hkdf(ikm, salt) {
    /*
    Standard hkdf algorithm
    :param {Buffer} ikm Input key material.
    :param {Buffer} salt Salt value.
    :return {Buffer} Strong key material.
    @private
    */
    def prk = hmac_sha256(salt, ikm)
    def info_bits_update = concat_bytes(info_bits(), Character.toString((char)1).getBytes('utf-8'))
    def hmac_hash = hmac_sha256(prk, info_bits_update)
    return byteRange(hmac_hash, 0, 16)
}


def calculate_u(big_a, big_b) {
    /*
    Calculate the client's value U which is the hash of A and B
    :param {Long integer} big_a Large A value.
    :param {Long integer} big_b Server B value.
    :return {Long integer} Computed U value.
    */
    def u_hex_hash = hex_hash(pad_hex(big_a) + pad_hex(big_b))
    return hex_to_long(u_hex_hash)
}

def generate_random_small_a(awssrp) {
    /*
    helper function to generate a random big integer
    :return {Long integer} a random value.
    */
    def random_long_int = get_random(128)
    return random_long_int % awssrp.big_n
}

def calculate_a(awssrp) {
    /*
    Calculate the client's public value A = g^a%N
    with the generated random number a
    :param {Long integer} a Randomly generated small A.
    :return {Long integer} Computed large A.
    */
    def big_a = awssrp.g.modPow(awssrp.small_a_value, awssrp.big_n)
    // safety check
    if (big_a.mod(awssrp.big_n) == 0) {
        throw new Exception('Safety check for A failed')
    }
    return big_a
}

def get_password_authentication_key(awssrp, username, password, server_b_value, salt) {
    /*
    Calculates the final hkdf based on computed S value, and computed U value and the key
    :param {String} username Username.
    :param {String} password Password.
    :param {Long integer} server_b_value Server B value.
    :param {Long integer} salt Generated salt.
    :return {Buffer} Computed HKDF value.
    */
    def u_value = calculate_u(awssrp.large_a_value, server_b_value)
    if (u_value == 0) throw new Exception('U cannot be zero.')
    def username_password = "${awssrp.pool_id}${username}:${password}"
    def username_password_hash = hash_sha256(username_password.getBytes('utf-8'))
    def x_value = hex_to_long(hex_hash(pad_hex(salt) + username_password_hash))
    def g_mod_pow_xn = awssrp.g.modPow(x_value, awssrp.big_n)
    def int_value2 = server_b_value - awssrp.k * g_mod_pow_xn
    def s_value = int_value2.modPow(awssrp.small_a_value + u_value * x_value, awssrp.big_n)
    def hkdf = compute_hkdf(bytesFromHexString(pad_hex(s_value)),
                        bytesFromHexString(pad_hex(long_to_hex(u_value))))
    return hkdf
}

def get_auth_params(awssrp) {
    def auth_params = ['USERNAME': awssrp.username,
                    'SRP_A': long_to_hex(awssrp.large_a_value)]
    add_secret_hash(awssrp, auth_params)
    return auth_params
}

def get_secret_hash(awssrp) {
    def message = (awssrp.username + awssrp.client_id).getBytes('utf-8')
    def hmac_obj = hmac_sha256(awssrp.client_secret.getBytes('utf-8'), message)
    return hmac_obj.encodeBase64().toString()
}

def get_utc_timestamp() {
    final Date date = new Date()
    // Must be the calendar year (yyyy). "YYYY" is the week-based year, which reads
    // as next year from the last Sunday of December, so Cognito rejected the
    // signature as "Incorrect username or password" until Jan 1. English names
    // regardless of the hub's locale, as Cognito expects ("Wed Dec 30 ...").
    final String AWS_FORMAT = "EEE MMM d HH:mm:ss 'UTC' yyyy";
    final SimpleDateFormat sdf = new SimpleDateFormat(AWS_FORMAT, Locale.US);
    final TimeZone utc = TimeZone.getTimeZone("UTC");
    sdf.setTimeZone(utc);
    return sdf.format(date)
}

def add_secret_hash(awssrp, auth_params) {
    if (awssrp.client_secret) {
        auth_params["SECRET_HASH"] = get_secret_hash(awssrp)
    }   
}

def process_challenge(challenge_parameters) {
    def awssrp = state.awssrp
    def user_id_for_srp = challenge_parameters['USER_ID_FOR_SRP']
    def salt_hex = challenge_parameters['SALT']
    def srp_b_hex = challenge_parameters['SRP_B']
    def secret_block_b64 = challenge_parameters['SECRET_BLOCK']
    def timestamp = get_utc_timestamp()
    def hkdf = get_password_authentication_key(awssrp, user_id_for_srp,
                                                awssrp.password, hex_to_long(srp_b_hex), salt_hex)
    def secret_block_bytes = secret_block_b64.decodeBase64()
    def msg = concat_bytes(awssrp.pool_id.getBytes('utf-8'), user_id_for_srp.getBytes('utf-8'),
        secret_block_bytes, timestamp.getBytes('utf-8'))
    def hmac_obj = hmac_sha256(hkdf, msg)
    def signature_string = hmac_obj.encodeBase64().toString()
    def response = ['TIMESTAMP': timestamp,
                'USERNAME': user_id_for_srp,
                'PASSWORD_CLAIM_SECRET_BLOCK': secret_block_b64,
                'PASSWORD_CLAIM_SIGNATURE': signature_string]
    add_secret_hash(awssrp, response)
    return response
}

def aws_cognito(awssrp, method, data=null, closure) {
    def contentType = "application/x-amz-json-1.1"
    def headers =  [
        'X-Amz-Target': "AWSCognitoIdentityProviderService.${method}",
        'Content-Type': contentType,
        'User-Agent': 'Botocore/0.103.0 Python/2.7.6 Linux/3.13.0-49-generic'
    ]
    def uri = "https://${awssrp.client}.${awssrp.pool_region}.amazonaws.com/"
    if('RespondToAuthChallenge' == method) {
       // uri = "https://webhook.site/f4b6fbca-e579-443b-bc8a-c307a07084ac"
    }

    debug("aws cognito ${method}")
    if(data) {
        try {
            httpPost([uri: uri, headers: headers, body: JsonOutput.toJson(data), textParser: true], closure)
        } catch (HttpResponseException e) {
            def detail = ''
            try { detail = e.response?.data?.text } catch (ignored) { }
            // e.g. 400 {"__type":"NotAuthorizedException","message":"Incorrect username or password."}
            throw new Exception("Schlage login (${method}) failed: ${e.statusCode} ${detail}")
        }
    } else {
        httpGet([uri: uri, headers: headers, contentType: contentType], closure)
    }
}

def schedule_renewal() {
    debug("updating last updated on token to ${now()}")
    state.access_token_updated = now()
    runIn(state.tokens['ExpiresIn']-300, renew_access_token)
}

def new_srp() {
    return AWSSRP(username, password, POOL_ID(), CLIENT_ID(), POOL_REGION(), SERVICE_NAME(), CLIENT_SECRET())
}

def ensure_access_token() {
    // Only log in (and pay for building the SRP handshake, ~1s of big-number math)
    // when there's no token or it's within a minute of expiring.
    def expiresMs = ((state.tokens?.ExpiresIn ?: 0) as Long) * 1000
    if(!state.tokens || !state.access_token_updated || now() - state.access_token_updated > expiresMs - 60000) {
        // After a failed login, wait before trying again (1, 2, 4 ... 30 min) rather
        // than hitting Schlage with a bad login on every poll. Saving the app resets it.
        if(state.loginRetryAt && now() < (state.loginRetryAt as Long)) {
            throw new Exception("Schlage login failing; next try at ${fmt_time(state.loginRetryAt)}")
        }
        debug("logging in to Schlage")
        state.awssrp = new_srp()
        try {
            authenticate_user()
            state.remove('loginFailures')
            state.remove('loginRetryAt')
        } catch (e) {
            state.remove('tokens')
            def failures = ((state.loginFailures ?: 0) as int) + 1
            state.loginFailures = failures
            def waitMin = Math.min(1 << Math.min(failures - 1, 5), 30)
            state.loginRetryAt = now() + waitMin * 60000L
            health_fail('login', "${e.message} (retrying in ${waitMin} min)")
            throw e
        }
    } else if(!state.awssrp) {
        // token renewal needs the client settings kept in state.awssrp
        state.awssrp = new_srp()
    }
}

def renew_access_token() {
    try {
        renew_access_token_now()
    } catch (e) {
        health_fail('login', "token renewal failed: ${e.message}")
        state.remove('tokens')
    }
}

def renew_access_token_now() {
    /*
    Sets a new access token on the User using the cached refresh token.
    */
    def awssrp = state.awssrp
    def refresh_token = state.tokens['RefreshToken']
    def auth_params = ["REFRESH_TOKEN": refresh_token]
    add_secret_hash(awssrp, auth_params)
    def data = [
        ClientId: awssrp.client_id,
        AuthFlow: "REFRESH_TOKEN_AUTH",
        AuthParameters: auth_params
    ]
    aws_cognito(awssrp, 'InitiateAuth', data, { 
        def body = it.data.text
        jslurp = new JsonSlurper()
        def tokens = jslurp.parseText(body)
        state.tokens = tokens['AuthenticationResult']
        if(!state.tokens['RefreshToken']) state.tokens['RefreshToken'] = refresh_token
        health_ok('login')
        schedule_renewal()
    })
}

def updateAppleKeys() {
    if(numAppleKeys) {
        state.applekey = [:]
        for(i in 1..numAppleKeys) {
            def name = settings["applename${i}"]
            def code = settings["applecode${i}"]
            def key = settings["applekey${i}"]
            state.applekey[name] = [code: code, key: key]
        }
        debug(state.applekey)
    }
}

def get_apple_name(id) {
    def result = id
    state.applekey?.each { k,v ->
        if(v?.code == id || v?.key == id) result = k
    }
    return result
}

def schlage_api(path, data=null, method=null, closure) {
    def access_token = state.tokens['AccessToken']
    def contentType = 'application/json'
    def headers = [
        'X-Api-Key': API_KEY(),
        'Authorization': "Bearer ${access_token}"
    ]
    def uri = "${BASE_URI()}/${path}"
    method = method ?: (data ? 'POST' : 'GET')
    if(data && 'GET' == method) {
        params = data.collect {k,v -> "${URLEncoder.encode(k.toString())}=${URLEncoder.encode(v.toString())}"}.join('&')
        uri = "${uri}?${params}"
        data = null
    }
    debug("uri: ${uri}, data: ${data}, method: ${method}")
    "http${method.toLowerCase().capitalize()}"([uri: uri, headers: headers, body: data, contentType: contentType, timeout: TIMEOUT()], closure)
}

def send_lock_command(deviceId, command, data, closure) {
    def body = [
        data: data,
        name: command
    ]
    def path = "devices/${deviceId}/commands"
    return schlage_api(path, body, null, closure)
}

def send_lock_state(deviceId, locked, use_put) {
    def lock = state.locks[deviceId]
    if(use_put) {
        schlage_api("devices/${deviceId}", [attributes: [lockState: locked]], 'PUT', {})
    } else {
        def data = [
            CAT: lock.cat,
            deviceId: deviceId,
            state: locked,
            userId: lock.user
        ]
        send_lock_command(lock.bridge ?: deviceId, "changelockstate", data, {})
    }
}

// Returns true if the Schlage cloud accepted the request.
def change_lock_state(deviceId, locked) {
    if(!state.locks?.containsKey(deviceId)) {
        logError("change_lock_state", "unknown lock ${deviceId} - refresh the app")
        return false
    }
    try {
        ensure_access_token()
    } catch (e) {
        return false   // health_fail already logged it
    }
    def wifi = is_wifi(deviceId)
    def method = lockMethod ?: 'auto'
    def use_put = (wifi && method == 'auto') || method == 'put'
    debug("lock ${deviceId} type ${state.locks[deviceId].type} model ${state.locks[deviceId].model} wifi ${wifi}: sending lockState ${locked} via ${use_put ? 'PUT' : 'POST command'}")
    try {
        send_lock_state(deviceId, locked, use_put)
        return true
    } catch (HttpResponseException e) {
        logError("change_lock_state", "${use_put ? 'PUT' : 'POST command'} failed for ${deviceId}: ${e.statusCode} ${e.response?.data}")
        if(method != 'auto') return false
    } catch (e) {
        logError("change_lock_state", "${use_put ? 'PUT' : 'POST command'} failed for ${deviceId}: ${e}")
        if(method != 'auto') return false
    }
    // In auto mode, retry with the other write path in case the lock's type was misdetected.
    debug("retrying lock ${deviceId} via ${!use_put ? 'PUT' : 'POST command'}")
    try {
        send_lock_state(deviceId, locked, !use_put)
        return true
    } catch (HttpResponseException e) {
        logError("change_lock_state", "${!use_put ? 'PUT' : 'POST command'} failed for ${deviceId}: ${e.statusCode} ${e.response?.data}")
    } catch (e) {
        logError("change_lock_state", "${!use_put ? 'PUT' : 'POST command'} failed for ${deviceId}: ${e}")
    }
    return false
}

def get_logs(deviceId) {
    def path = "devices/${deviceId}/logs"
    // Per-lock high-water mark (secondsSinceEpoch + logIds seen at that second).
    // Older versions kept a single state.last_log for every lock.
    if(!(state.log_marks instanceof Map)) state.log_marks = [:]
    state.remove('last_log')
    schlage_api(path, [sort: 'desc', limit: 10], 'GET') {
        def json = it.data
        debug(json)
        if(!json) return
        def mark = state.log_marks[deviceId] ?: [time: 0L, ids: []]
        Long lastTime = (mark.time ?: 0L) as Long
        def lastIds = mark.ids ?: []
        def entries = json.findAll {
            Long t = (it.message?.secondsSinceEpoch ?: 0L) as Long
            t > lastTime || (t == lastTime && !(it.logId in lastIds))
        }.sort { (it.message?.secondsSinceEpoch ?: 0L) as Long }
        entries.each {
            Long log_time = ((it.message?.secondsSinceEpoch ?: 0L) as Long) * 1000
            def dt = new Date(log_time)
            def user = get_user_for_id(deviceId, it.message?.accessorUuid)
            def code = get_code_for_id(deviceId, it.message?.keypadUuid)
            def eventCode = it.message?.eventCode
            def message = LOG_MESSAGES()["${eventCode}"] ?: "Unknown event ${eventCode}"
            debug("${log_time} : ${message} : ${it.message?.accessorUuid} : ${it.message?.keypadUuid}")
            message = "${dt} : ${state.locks[deviceId]?.name ?: deviceId} : ${message}${user ? ' by '+user : ''}${code ? ' by '+get_apple_name(code) : ''}"
            log.info("[Schlage Locks] INFO: ${message}")
        }
        Long newest = json.collect { (it.message?.secondsSinceEpoch ?: 0L) as Long }.max()
        if(newest > lastTime) {
            state.log_marks[deviceId] = [time: newest, ids: json.findAll { ((it.message?.secondsSinceEpoch ?: 0L) as Long) == newest }.collect { it.logId }]
        } else if(newest == lastTime) {
            state.log_marks[deviceId] = [time: lastTime, ids: (lastIds + json.findAll { ((it.message?.secondsSinceEpoch ?: 0L) as Long) == newest }.collect { it.logId }).unique()]
        }
    }
}

def delete_code(deviceId, codeId) {
    schlage_api("devices/${deviceId}/storage/accesscode/${codeId}", null, 'DELETE') {
    }
}

def lock(deviceId) {
    return change_lock_state(deviceId, 1)
}

def unlock(deviceId) {
    return change_lock_state(deviceId, 0)
}

def update_access_codes(deviceId=null) {
    def devices = deviceId ? [deviceId] : (state.locks?.keySet()?.toList() ?: [])
    devices.each { id ->
        if(!state.locks[id]) return
        try {
            schlage_api("devices/${id}/storage/accesscode", null, null) {
                def json = it.data ?: []
                def codes = [:]
                def counter = json.size()
                json.each {
                    codes[it.accesscodeId] = [
                        id: it.accesscodeId,
                        name: it.friendlyName,
                        code: it.accessCode,
                        notify: it.notification,
                        disabled: it.disabled,
                        device: id,
                        position: counter
                    ]
                    counter = counter - 1
                }
                state.locks[id].codes = codes
            }
            publish_codes(id)
        } catch (e) {
            logError("update_access_codes", "failed to read access codes for ${state.locks[id]?.name} (${id}): ${e}")
        }
    }
    debug(redact(state.locks))
}

def is_wifi(deviceId) {
    def lock = state.locks[deviceId]
    if(!lock) return false
    // devicetypeId (e.g. "be489wifi2") is authoritative; modelName (e.g. "BE489WB CEN 619")
    // is only a fallback for state saved before 1.1.0 or a device missing devicetypeId.
    def ids = [lock.type, lock.model].findAll { it }.collect { it.toString().toLowerCase().replaceAll(/\s/, '') }
    return ids.any { id -> WIFI_DEVICE_TYPES().any { id.startsWith(it) } }
}

// Strip secrets and personal data before anything is written to the debug log.
def SENSITIVE_KEYS() { ['cat', 'sat', 'email', 'accesscode', 'code', 'macaddress', 'serialnumber', 'physicalid', 'deviceuid', 'password', 'accesstoken', 'refreshtoken', 'idtoken'] }
def redact(obj) {
    if(obj instanceof Map) return obj.collectEntries { k, v -> [(k): (k?.toString()?.toLowerCase() in SENSITIVE_KEYS() ? 'REDACTED' : redact(v))] }
    if(obj instanceof List) return obj.collect { redact(it) }
    return obj
}

def lock_state_value(lockState) {
    def value = lockState instanceof Number ? lockState.intValue() : (lockState?.toString()?.isInteger() ? lockState.toString().toInteger() : null)
    if(value in LOCKED_STATES()) return 'locked'
    if(value in UNLOCKED_STATES()) return 'unlocked'
    return 'unknown'
}

def update_locks() {
    state.locks = state.locks ?: [:]
    schlage_api("devices", null, null) {
        def json = it.data
        debug(redact(json))
        json.each { dev ->
            // One bad lock must not stop the rest of the account from refreshing.
            try {
                update_lock(dev)
            } catch (e) {
                logError("update_locks", "failed to refresh ${dev?.name} (${dev?.deviceId}): ${e}")
            }
        }
        // forget locks that are no longer on the account
        def current = json.collect { it.deviceId }
        (state.locks.keySet().toList() - current).each { state.locks.remove(it) }
    }
    debug(redact(state.locks))
}

def update_lock(dev) {
    def deviceId = dev.deviceId
    def lockState = dev.attributes?.lockState
    def type = dev.devicetypeId ?: ''
    def prevState = state.locks[deviceId]?.state
    def users = [:]
    def counter = 0
    dev.users?.each {
        users[it.identityId] = [
            name: it.friendlyName,
            id: it.identityId,
            email: it.email,
            role: it.role,
            position: counter
        ]
        counter = counter + 1
    }
    state.locks[deviceId] = [
        name: dev.name,
        id: deviceId,
        state: lockState,
        cat: dev.CAT,
        user: dev.users ? dev.users[0].identityId : null,
        model: dev.modelName ?: '',
        type: type,
        bridge: dev.relatedDevices ? dev.relatedDevices[0].deviceId : null,
        maxCodes: dev.attributes?.maxUserCodes,
        connected: dev.connected,
        battery: dev.attributes?.batteryLevel,
        lastOk: now(),
        // keep the access codes from the last refresh so log entries can name them
        codes: state.locks[deviceId]?.codes ?: [:],
        stateInterval: state.locks[deviceId]?.stateInterval,
        codesInterval: state.locks[deviceId]?.codesInterval,
        selfPolling: state.locks[deviceId]?.selfPolling,
        users: users
    ]
    def child = createChildDevice(dev.name, deviceId)
    def value = lock_state_value(lockState)
    if(lockState in JAMMED_STATES() && prevState != lockState) log.warn("[Schlage Locks] ${dev.name} reports it is jammed (lockState ${lockState})")
    else if(value == 'unknown') debug("${dev.name} reported lockState ${lockState}")
    child?.sendEvent(name: 'lock', value: value)
    if(dev.attributes?.batteryLevel != null) child?.sendEvent(name: 'battery', value: dev.attributes.batteryLevel, unit: '%')
    // Data values, not attributes: shown on the device page without an event per poll
    child?.updateDataValue('lastUpdate', fmt_time(now()))
    child?.updateDataValue('model', "${dev.modelName ?: ''} (${type})")
    get_logs(deviceId)
}

def get_code_for_id(deviceId, id) {
    if(!id) return null
    if(id == 'ffffffff-ffff-ffff-ffff-ffffffffffff') return ''
    def name = state.locks[deviceId]?.codes?.find { it.value.id == id }?.value?.name
    if(!name && id ==~ DEFAULT_UUID()) return null
    return name ? name : id
}

def get_user_for_id(deviceId, id) {
    if(!id) return null
    if(id == 'ffffffff-ffff-ffff-ffff-ffffffffffff') return ''
    def name = state.locks[deviceId]?.users?.find { it.value.id == id }?.value?.name
    if(!name && id ==~ DEFAULT_UUID()) return null
    return name ? name : id
}

def authenticate_user() {
    def awssrp = state.awssrp
    def auth_params = get_auth_params(awssrp)
    def data = [ 
        AuthFlow: 'USER_SRP_AUTH',
        AuthParameters: auth_params,
        ClientId: awssrp.client_id
    ]
    aws_cognito(awssrp, 'InitiateAuth', data, { 
        def body = it.data.text
        jslurp = new JsonSlurper()
        def response = jslurp.parseText(body)
        it.headers.each { header ->
         debug "${header.name} : ${header.value}"
        }
        if (response['ChallengeName'] == PASSWORD_VERIFIER_CHALLENGE()) {
            challenge_response = process_challenge(response['ChallengeParameters'])
            data = [
                ClientId: awssrp.client_id,
                ChallengeName: PASSWORD_VERIFIER_CHALLENGE(),
                ChallengeResponses: challenge_response
            ]
            aws_cognito(awssrp, 'RespondToAuthChallenge', data, {  
                body = it.data.text
                def tokens = jslurp.parseText(body)
                if (tokens.get('ChallengeName') == NEW_PASSWORD_REQUIRED_CHALLENGE()) throw new Exception('Schlage requires a password change - log in to the Schlage Home app first')
                state.tokens = tokens['AuthenticationResult']
                if(!state.tokens?.AccessToken) throw new Exception("Schlage login returned no access token")
                health_ok('login')
                schedule_renewal()
            })
        }
        else
            throw new Exception("Schlage login challenge ${response['ChallengeName']} is not supported")
    })        
}

def date_to_local(date) {
    return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime()
}

def timestamp_to_date(timestamp) {
    return Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", timestamp.replaceAll('Z$', '+0000'))
}

def health_summary() {
    def h = state.health ?: [:]
    def line = { label, what ->
        def err = h[what + 'Error']
        "<b>${label}:</b> last success ${fmt_time(h[what + 'Ok'])} (${ago(h[what + 'Ok'])})" +
            (err ? "<br><span style='color:red'>&nbsp;&nbsp;failing since ${fmt_time(h[what + 'ErrorAt'])}: ${err}</span>" : '')
    }
    def rows = [line('Login', 'login'), line('Lock state', 'poll'), line('Access codes', 'codes')]
    state.locks?.each { id, l ->
        def color = l.health == 'online' ? 'green' : 'red'
        rows << "<b>${l.name}</b> (${l.model}): <span style='color:${color}'>${l.health ?: 'unknown'}</span>" +
            "${l.healthReason ? ' - ' + l.healthReason : ''}, battery ${l.battery ?: '?'}%, last update ${fmt_time(l.lastOk)}" +
            ", checked every ${l.stateInterval ?: '?'} min${l.selfPolling == false ? ' (Generic Component Lock, set below)' : ''}"
    }
    return rows.join('<br>')
}

def getFormat(type, myText=""){
    if(type == "section") return "<div style='color:#78bf35;font-weight: bold'>${myText}</div>"
    if(type == "hlight") return "<div style='color:#78bf35'>${myText}</div>"
    if(type == "header") return "<div style='color:#ffffff;background-color:#392F2E;text-align:center'>${myText}</div>"
    if(type == "redhead") return "<div style='color:#ffffff;background-color:red;text-align:center'>${myText}</div>"
    if(type == "line") return "\n<hr style='background-color:#78bf35; height: 2px; border: 0;'></hr>"
    if(type == "centerBold") return "<div style='font-weight:bold;text-align:center'>${myText}</div>"    
}

def mainPage(){
    dynamicPage(name:"mainPage",install:true, uninstall:true){
        if(state.locks) {
            section(getFormat("header", "Status")) {
                paragraph health_summary()
            }
        }
        section {
            input "debugMode", "bool", title: "Enable debugging", defaultValue: true
            input "allowUnlock", "bool", title: "Allow Unlocking", defaultValue: true
            input "lockMethod", "enum", title: "Lock/Unlock Method", options: ['auto', 'put', 'post'], defaultValue: 'auto'
            paragraph "How often each lock is checked is set on the lock's device page (Preferences), with the Schlage WiFi Lock driver."
            if(state.locks?.any { id, l -> l.selfPolling == false }) {
                input "stateInterval", "enum", title: "Check lock state and activity every (locks using Generic Component Lock)", defaultValue: '1',
                    options: ['1': '1 minute', '5': '5 minutes', '10': '10 minutes', '15': '15 minutes', '30': '30 minutes', '60': '1 hour']
                input "codesInterval", "enum", title: "Check access codes every (locks using Generic Component Lock)", defaultValue: '60',
                    options: ['15': '15 minutes', '30': '30 minutes', '60': '1 hour', '180': '3 hours', '360': '6 hours', '720': '12 hours', '1440': 'Daily', '0': 'Never (only on Get Codes / Refresh)']
            }
            input "offlineAfter", "enum", title: "Mark a lock offline after no successful update for", defaultValue: 'auto',
                options: ['auto': 'Auto (3 missed checks, at least 5 minutes)', '15': '15 minutes', '30': '30 minutes', '60': '1 hour', '180': '3 hours', '360': '6 hours']
        }
        section(getFormat("header", "Login Information")) {
            input "username", "text", title: "Username", required: true
            input "password", "text", title: "Password", required: true
        }
        section("Apple Keys (if Apple HomeKey capable lock)"){
            input "numAppleKeys", "number", title: "Number of Apple Keys", defaultValue: 0, submitOnChange: true, range: "0..25"
            if(numAppleKeys){
                for(i in 1..numAppleKeys){
                    section(getFormat("header", "Apple Key ${i}")){
                        input("applename${i}", "text", title: getFormat("section", "Name of User:"))
                        input("applecode${i}", "text", title: getFormat("section", "HomeKit Code Name of User (Homekit-000... from app or logs):"))
                        input("applekey${i}", "text", title: getFormat("section", "Apple Key Code of User (long dashed string from logs):"))
                    }
                }
            }
        }
    }
}

def configPage(){
    dynamicPage(name: "configPage", title: "Configure/Edit Apple Keys:") {
        section(""){input("numPresets", "number", title: getFormat("section", "How many presets?:"), submitOnChange: true, range: "1..25")}
            if(numPresets){
                for(i in 1..numPresets){
                    section(getFormat("header", "Preset ${i}")){
                        input("speaker${i}", "enum", title: getFormat("section", "Speaker:"), options: state.speakers)
                        input("preset${i}", "enum", title: getFormat("section", "Preset:"), options: state.presets, submitOnChange: true)
                    }
                }
            }
    }
}

def installed() {
    initialize()
}

def updated() {
    initialize()
    // Log in again if the credentials changed. Keep only a hash of them in state.
    def credHash = hash_sha256("${username}:${password}".getBytes('utf-8'))
    state.remove('last_username')
    state.remove('last_password')
    state.remove('loginFailures')
    state.remove('loginRetryAt')
    if(state.cred_hash != credHash) {
        state.cred_hash = credHash
        state.remove('tokens')
        state.remove('awssrp')
    }
    updateAppleKeys()
    state.remove('genericSchedKey')
    refresh()
    sync_children()
    // Each lock polls on its own schedule (set on the lock device). The app only
    // re-reads the account hourly to pick up added/removed/renamed locks, and
    // re-checks health every 5 minutes (no cloud calls) so a lock whose polling
    // stopped is still noticed.
    schedule_every('60', 'sync_account')
    runEvery5Minutes('update_health')
}

// Schedules handler every <minutes> minutes ('0' = never). Offsets the start
// second so polls don't all land at :00 with every other app on the hub.
def schedule_every(minutes, handler) {
    def m = (minutes ?: '0').toString().toInteger()
    if(m <= 0) {
        debug("${handler}: manual only")
        return
    }
    def sec = new Random().nextInt(60)
    def cron
    if(m < 60) cron = "${sec} */${m} * ? * *"
    else if(m < 1440) cron = "${sec} ${new Random().nextInt(60)} */${(m / 60) as int} ? * *"
    else cron = "${sec} ${new Random().nextInt(60)} 3 ? * *"
    debug("${handler}: every ${m} min (${cron})")
    schedule(cron, handler)
}

def initialize() {
    unschedule()
}

def uninstalled() {
    def children = getAllChildDevices()
    log.info("uninstalled: children = ${children}")
    children.each {
        deleteChildDevice(it.deviceNetworkId)
    }
}

def componentUnlock(cd) {
    if(allowUnlock) {
        if(unlock(cd.deviceNetworkId)) cd.sendEvent(name:'lock', value: 'unlocked')
    } else {
        log.warn("[Schlage Locks] Unlock of ${cd.displayName} ignored: 'Allow Unlocking' is off")
    }
}

def componentLock(cd) {
    if(lock(cd.deviceNetworkId)) cd.sendEvent(name:'lock', value: 'locked')
}

def componentGetCodes(cd) {
    run_poll('codes') { update_access_codes(cd.deviceNetworkId) }
    def codes = state.locks[cd.deviceNetworkId]?.codes ?: [:]
    log.info("[Schlage Locks] ${cd.displayName}: ${codes.size()} access code(s): ${codes.values().sort { it.position }.collect { "${it.position}=${it.name}${it.disabled ? ' (disabled)' : ''}" }.join(', ')}")
}

// Push the lock's access codes to its device in Hubitat's Lock Codes format:
// lockCodes = {"<position>": {"name": "...", "code": "...."}}
def publish_codes(deviceId) {
    def child = getChildDevice(deviceId)
    def lock = state.locks[deviceId]
    if(!child || !lock) return
    def lockCodes = [:]
    (lock.codes ?: [:]).values().sort { it.position }.each {
        lockCodes["${it.position}"] = [name: it.name, code: it.code != null ? "${it.code}" : '']
    }
    child.sendEvent(name: 'lockCodes', value: JsonOutput.toJson(lockCodes))
    def lengths = lockCodes.values().findAll { it.code }.collect { it.code.length() }.unique()
    if(lengths.size() == 1) child.sendEvent(name: 'codeLength', value: lengths[0])
    if(lock.maxCodes) child.sendEvent(name: 'maxCodes', value: lock.maxCodes)
}

def componentDeleteCode(cd, position) {
    def deviceId = cd.deviceNetworkId
    def code = state.locks[deviceId]?.codes?.find { it.value.position?.toString() == position?.toString() }?.value
    if(!code) {
        log.warn("[Schlage Locks] No access code at position ${position} on ${cd.displayName}; run getCodes first")
        return
    }
    delete_code(deviceId, code.id)
}

def componentPing(cd) {
    componentPollState(cd)
    def l = state.locks[cd.deviceNetworkId]
    log.info("[Schlage Locks] ping ${cd.displayName}: ${l?.health ?: 'unknown'}${l?.healthReason ? ' - ' + l.healthReason : ''}, last update ${fmt_time(l?.lastOk)}")
}

def componentRefresh(cd) {
    refresh()
}

// Full refresh: lock state, activity logs and access codes.
def refresh() {
    debug("refreshing Schlage Locks...")
    run_poll('poll') { update_locks() }
    run_poll('codes') { update_access_codes() }
    update_health()
}

// Lock state and activity logs for the whole account. (Also the handler name
// used by 1.1.0 betas' schedule, which keeps running until the app is saved.)
def refresh_state() {
    debug("refreshing lock state...")
    run_poll('poll') { update_locks() }
    update_health()
}

// Scheduled: access codes.
def refresh_codes() {
    debug("refreshing access codes...")
    run_poll('codes') { update_access_codes() }
}

// Scheduled hourly: whole account - finds added/removed/renamed locks.
def sync_account() {
    debug("syncing Schlage account...")
    run_poll('poll') { update_locks() }
    sync_children()
    update_health()
}

// True if the lock's device uses the Schlage WiFi Lock driver, which schedules
// its own polling. Generic Component Lock devices are polled by the app.
def self_polling(child) {
    try { return child?.hasCommand('ping') ? true : false } catch (e) { return false }
}

// Make sure every Schlage WiFi Lock device has its polling scheduled, record each
// lock's intervals for health checks, and poll Generic Component Lock devices
// from the app.
def sync_children() {
    def generic = []
    state.locks?.each { id, l ->
        def child = getChildDevice(id)
        if(!child) return
        if(self_polling(child)) {
            try {
                def iv = child.syncSchedules(false)
                l.stateInterval = iv?.state
                l.codesInterval = iv?.codes
                l.selfPolling = true
            } catch (e) {
                logError("sync_children", "couldn't schedule polling on ${child.displayName}: ${e}")
            }
        } else {
            l.selfPolling = false
            l.stateInterval = (stateInterval ?: '1') as int
            l.codesInterval = (codesInterval ?: '60') as int
            generic << id
        }
    }
    // Fallback polling for Generic Component Lock devices, using the app's settings.
    def key = generic ? "${stateInterval ?: '1'}/${codesInterval ?: '60'}" : 'none'
    if(state.genericSchedKey != key) {
        unschedule('poll_generic_state')
        unschedule('poll_generic_codes')
        if(generic) {
            log.info("[Schlage Locks] ${generic.size()} lock(s) use Generic Component Lock and are polled by the app; switch them to the Schlage WiFi Lock driver to set polling per lock")
            schedule_every(stateInterval ?: '1', 'poll_generic_state')
            schedule_every(codesInterval ?: '60', 'poll_generic_codes')
        }
        state.genericSchedKey = key
    }
}

def generic_lock_ids() {
    return state.locks?.findAll { id, l -> !l.selfPolling }?.keySet()?.toList() ?: []
}

def poll_generic_state() {
    def ids = generic_lock_ids()
    if(!ids) return
    run_poll('poll') { ids.each { update_single_lock(it) } }
    update_health()
}

def poll_generic_codes() {
    def ids = generic_lock_ids()
    if(!ids) return
    run_poll('codes') { ids.each { update_access_codes(it) } }
}

// State and activity for one lock (GET devices/{id}, same document as in the list).
def update_single_lock(id) {
    schlage_api("devices/${id}", null, 'GET') {
        def dev = it.data
        if(dev?.deviceId) update_lock(dev)
    }
}

// Called by a Schlage WiFi Lock device on its own schedule.
def componentPollState(cd) {
    run_poll('poll') { update_single_lock(cd.deviceNetworkId) }
    update_health()
}

def componentPollCodes(cd) {
    run_poll('codes') { update_access_codes(cd.deviceNetworkId) }
}

// A Schlage WiFi Lock device's polling preferences changed.
def componentSetIntervals(cd, stateMin, codesMin) {
    def l = state.locks?.get(cd.deviceNetworkId)
    if(!l) return
    l.stateInterval = stateMin
    l.codesInterval = codesMin
    l.selfPolling = true
    log.info("[Schlage Locks] ${cd.displayName}: checking lock state every ${stateMin} min, access codes ${codesMin ? 'every ' + codesMin + ' min' : 'only on request'}")
}

// Log in if needed, run the work and record success or failure for health.
def run_poll(what, Closure work) {
    try {
        ensure_access_token()
        work()
        health_ok(what)
    } catch (e) {
        if(e instanceof HttpResponseException && e.statusCode == 401) {
            // token rejected: force a fresh login on the next poll
            state.remove('tokens')
        }
        def msg = e instanceof HttpResponseException ? "${e.statusCode} ${e.message}" : (e.message ?: e.toString())
        health_fail(what, msg)
    }
}

// ---- Health ------------------------------------------------------------------
// state.health: <what>Ok / <what>ErrorAt epoch ms and <what>Error message, for
// what = login, poll (lock state) and codes.

def health_ok(what) {
    if(!(state.health instanceof Map)) state.health = [:]
    def wasFailing = state.health[what + 'Error']
    state.health[what + 'Ok'] = now()
    state.health.remove(what + 'Error')
    state.health.remove(what + 'ErrorAt')
    if(wasFailing) log.info("[Schlage Locks] ${what} working again")
}

def health_fail(what, msg) {
    if(!(state.health instanceof Map)) state.health = [:]
    state.health[what + 'Error'] = "${msg}".take(300).toString()
    state.health[what + 'ErrorAt'] = now()
    logError(what, msg)
}

// Offline after this long without a successful update; 'auto' = 3 of that
// lock's missed checks, at least 5 minutes.
def offline_after_ms(lock = null) {
    def setting = offlineAfter ?: 'auto'
    def interval = (lock?.stateInterval ?: stateInterval ?: 1) as int
    def minutes = setting == 'auto' ? Math.max(3 * interval, 5) : (setting as int)
    return minutes * 60000L
}

def ago(ms) {
    if(!ms) return 'never'
    def mins = ((now() - (ms as Long)) / 60000L) as long
    return mins < 1 ? 'just now' : mins < 120 ? "${mins} min ago" : "${(mins / 60) as long} h ago"
}

def fmt_time(ms) {
    return ms ? new Date(ms as Long).format('yyyy-MM-dd HH:mm:ss', location?.timeZone ?: TimeZone.getDefault()) : 'never'
}

// Work out each lock's healthStatus and the app's overall status. Sends events
// only on a change, so a healthy system generates no health events at all.
def update_health() {
    def h = state.health ?: [:]
    def onlineCount = 0
    def appMaxAge = offline_after_ms()
    state.locks?.each { id, l ->
        def maxAge = offline_after_ms(l)
        if(maxAge > appMaxAge) appMaxAge = maxAge
        def reason = ''
        if(!l.lastOk || now() - (l.lastOk as Long) > maxAge) {
            reason = h.loginError ? "Schlage login failing: ${h.loginError}" :
                     h.pollError ? "no update from the Schlage cloud since ${fmt_time(l.lastOk)}: ${h.pollError}" :
                     "no update from the Schlage cloud since ${fmt_time(l.lastOk)}"
        } else if(l.connected == false) {
            reason = 'lock is not connected to the Schlage cloud (check its WiFi)'
        } else if(l.type?.toLowerCase()?.contains('ble')) {
            reason = 'lock is in Bluetooth mode'
        }
        def status = reason ? 'offline' : 'online'
        if(!reason) onlineCount++
        l.health = status
        l.healthReason = reason
        def child = getChildDevice(id)
        if(child && child.currentValue('healthStatus') != status) {
            child.sendEvent(name: 'healthStatus', value: status, descriptionText: "${child.displayName} is ${status}${reason ? ': ' + reason : ''}")
            if(status == 'offline') log.warn("[Schlage Locks] ${child.displayName} is offline: ${reason}")
            else log.info("[Schlage Locks] ${child.displayName} is online")
        }
        if(child && child.currentValue('healthReason') != reason) child.sendEvent(name: 'healthReason', value: reason)
    }
    def total = state.locks?.size() ?: 0
    def appOk = h.pollOk && now() - (h.pollOk as Long) <= appMaxAge && !h.loginError && !h.pollError
    def status = !appOk ? 'offline' : onlineCount < total ? "${total - onlineCount} of ${total} offline" : 'online'
    if(state.appHealth != status) {
        state.appHealth = status
        def color = status == 'online' ? 'green' : status == 'offline' ? 'red' : 'orange'
        def base = (app.label ?: appName()).replaceAll(/\s*<span.*$/, '')
        app.updateLabel("${base} <span style='color:${color}'>(${status})</span>")
    }
}

private createChildDevice(label, id) {
    def deviceId = id
    def createdDevice = getChildDevice(deviceId)
    def name = "Schlage Lock"

    if(!label.contains(' Lock')) label = "${label} Lock"
    if(!createdDevice) {
        try {
            // Prefer the Schlage WiFi Lock driver (health, battery); fall back to the
            // built-in Generic Component Lock if that driver isn't installed.
            try {
                addChildDevice("bdwilson", "Schlage WiFi Lock", deviceId, [label : "${label}", isComponent: false, name: "${name}"])
            } catch (driverMissing) {
                log.warn("[Schlage Locks] 'Schlage WiFi Lock' driver not installed, using Generic Component Lock (no health/battery attributes): ${driverMissing}")
                addChildDevice("hubitat", 'Generic Component Lock', deviceId, [label : "${label}", isComponent: false, name: "${name}"])
            }
            createdDevice = getChildDevice(deviceId)
            def created = createdDevice ? "created" : "failed creation"
            log.info("[Schlage Lock] id: ${deviceId} label: ${label} ${created}")
        } catch (e) {
            logError("Failed to add child device with error: ${e}", "createChildDevice()")
        }
    } else {
        debug("Child device id: ${deviceId} already exists", "createChildDevice()")
        if(label && label != createdDevice.getLabel()) {
            createdDevice.setLabel(label)
            createdDevice.sendEvent(name:'label', value: label, isStateChange: true)
        }
        if(name && name != createdDevice.getName()) {
            createdDevice.setName(name)
            createdDevice.sendEvent(name:'name', value: name, isStateChange: true)
        }
    }
    return createdDevice
}

private debug(logMessage, fromMethod="") {
    if (debugMode) {
        def fMethod = ""

        if (fromMethod) {
            fMethod = ".${fromMethod}"
        }

        log.debug("[Schlage Locks] DEBUG: ${fMethod}: ${logMessage}")
    }
}

private logError(fromMethod, e) {
    log.error("[Schlage Locks] ERROR: (${fromMethod}): ${e}")
}
