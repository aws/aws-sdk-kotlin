$version: "2"
namespace test

use aws.api#service
use aws.auth#sigv4
use aws.protocols#httpChecksum
use aws.protocols#restJson1
use smithy.rules#endpointRuleSet

@service(sdkId: "dontcare")
@restJson1
@sigv4(name: "dontcare")
@auth([sigv4])
@endpointRuleSet({
    "version": "1.0",
    "rules": [{ "type": "endpoint", "conditions": [], "endpoint": { "url": "https://example.com" } }],
    "parameters": {
        "Region": { "required": false, "type": "String", "builtIn": "AWS::Region" },
    }
})
service TestService {
    version: "2023-01-01",
    operations: [HttpChecksumOperation, HttpChecksumStreamingOperation]
}

@http(uri: "/HttpChecksumOperation", method: "POST")
@optionalAuth
@httpChecksum(
    requestChecksumRequired: true,
    requestAlgorithmMember: "checksumAlgorithm",
    requestValidationModeMember: "validationMode",
    responseAlgorithms: ["CRC32", "CRC32C", "CRC64NVME", "SHA1", "SHA256", "SHA512", "MD5", "XXHASH64", "XXHASH3", "XXHASH128"]
)
operation HttpChecksumOperation {
    input: SomeInput,
    output: SomeOutput
}

@input
structure SomeInput {
    @httpHeader("x-amz-request-algorithm")
    checksumAlgorithm: ChecksumAlgorithm
    
    @httpHeader("x-amz-response-validation-mode")
    validationMode: ValidationMode

    @httpHeader("x-amz-checksum-crc32")
    ChecksumCRC32: String
    
    @httpHeader("x-amz-checksum-crc32c")
    ChecksumCRC32C: String
    
    @httpHeader("x-amz-checksum-crc64nvme")
    ChecksumCRC64Nvme: String
    
    @httpHeader("x-amz-checksum-sha1")
    ChecksumSHA1: String
    
    @httpHeader("x-amz-checksum-sha256")
    ChecksumSHA256: String
    
    @httpHeader("x-amz-checksum-sha512")
    ChecksumSHA512: String
    
    @httpHeader("x-amz-checksum-md5")
    ChecksumMD5: String
    
    @httpHeader("x-amz-checksum-xxhash64")
    ChecksumXXHASH64: String
    
    @httpHeader("x-amz-checksum-xxhash3")
    ChecksumXXHASH3: String
    
    @httpHeader("x-amz-checksum-xxhash128")
    ChecksumXXHASH128: String
    
    @httpHeader("x-amz-checksum-foo")
    ChecksumFoo: String
    
    @httpPayload
    @required
    body: Blob
}

@output
structure SomeOutput {}

@http(uri: "/HttpChecksumStreamingOperation", method: "POST")
@optionalAuth
@httpChecksum(
    requestChecksumRequired: true,
    requestAlgorithmMember: "checksumAlgorithm",
    requestValidationModeMember: "validationMode",
    responseAlgorithms: ["CRC32", "CRC32C", "CRC64NVME", "SHA1", "SHA256", "SHA512", "MD5", "XXHASH64", "XXHASH3", "XXHASH128"]
)
operation HttpChecksumStreamingOperation {
    input: SomeStreamingInput,
    output: SomeStreamingOutput
}

@streaming
blob StreamingBlob

@input
structure SomeStreamingInput {
    @httpHeader("x-amz-request-algorithm")
    checksumAlgorithm: ChecksumAlgorithm
    
    @httpHeader("x-amz-response-validation-mode")
    validationMode: ValidationMode
    
    @httpPayload
    @required
    body: StreamingBlob
}

@output
structure SomeStreamingOutput {}

enum ChecksumAlgorithm {
    CRC32
    CRC32C
    CRC64NVME
    SHA1
    SHA256
    SHA512
    MD5
    XXHASH64
    XXHASH3
    XXHASH128
}

enum ValidationMode {
    ENABLED
}
