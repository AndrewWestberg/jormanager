package com.swiftmako.jormanager.model.metadata

import com.fasterxml.jackson.annotation.JsonProperty

data class Fields(
    @param:JsonProperty("AWSAccessKeyId")
    @get:JsonProperty("AWSAccessKeyId")
    val awsAccessKeyId: String,
    @param:JsonProperty("key")
    val key: String,
    @param:JsonProperty("policy")
    val policy: String,
    @param:JsonProperty("signature")
    val signature: String,
    @param:JsonProperty("x-amz-security-token")
    @get:JsonProperty("x-amz-security-token")
    val securityToken: String,
)
