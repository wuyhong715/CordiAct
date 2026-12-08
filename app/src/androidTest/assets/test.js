const { total } = require("./cart");
test("cart", () => assert(total([{ unitPrice: 5, quantity: 2 }]) === 12));
