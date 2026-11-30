const { total } = require("./src/cart");
test("cart multiplies price by quantity", () => {
    assert(total([{ unitPrice: 5, quantity: 2 }]) === 12, "Expected total of 12");
});
test("empty cart has no fee", () => {
    assert(total([]) === 0, "Expected total of 0");
});
