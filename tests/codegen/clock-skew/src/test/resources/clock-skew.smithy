$version: "2"
namespace aws.sdk.kotlin.test.clockskew

use aws.api#service
use aws.auth#sigv4
use aws.protocols#restJson1
use smithy.rules#endpointRuleSet

@service(sdkId: "Clock Skew Test")
@restJson1
@sigv4(name: "clock-skew-test")
@auth([sigv4])
@endpointRuleSet({
    "version": "1.0",
    "rules": [
        {
            "type": "endpoint",
            "conditions": [],
            "endpoint": {
                "url": "https://example.com"
            }
        }
    ],
    "parameters": {
        "Region": {
            "required": false,
            "type": "String",
            "builtIn": "AWS::Region"
        }
    }
})
service ClockSkewTest {
    version: "2026-12-02",
    operations: [GetValue]
}

@http(uri: "/", method: "GET")
@optionalAuth
operation GetValue {
    output: GetValueOutput
}

@output
structure GetValueOutput {}
