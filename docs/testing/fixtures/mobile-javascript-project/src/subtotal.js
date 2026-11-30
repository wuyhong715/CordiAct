exports.subtotal = items => items.reduce((sum, item) => sum + item.unitPrice, 0);
