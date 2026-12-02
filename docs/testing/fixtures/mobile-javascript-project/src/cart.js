const { subtotal } = require("./subtotal");
exports.total = items => subtotal(items) + 2;
