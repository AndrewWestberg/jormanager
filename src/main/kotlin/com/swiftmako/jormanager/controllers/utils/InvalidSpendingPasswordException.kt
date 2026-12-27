package com.swiftmako.jormanager.controllers.utils

class InvalidSpendingPasswordException(
    message: String = "Invalid spending password!",
) : IllegalArgumentException(message)
